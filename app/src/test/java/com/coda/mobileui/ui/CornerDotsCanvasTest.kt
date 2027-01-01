package com.coda.mobileui.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import kotlin.math.abs

/**
 * CornerDots（#1137，Compose Canvas 渲染层）的行为测试。
 *
 * 测试环境约定：Robolectric（PAUSED Looper）+ NATIVE 图形 + `createAndroidComposeRule`。
 *
 * **帧时钟由 Compose 测试规则的 [mainClock] 手动驱动**（`autoAdvance = false`，
 * 只用有界的 `advanceTimeBy` 推进）：组件用 `withFrameNanos` 自己做帧循环，若让
 * Robolectric 的 Choreographer/`idleFor` 去推一个无限帧循环，主线程会一直有到期的帧回调，
 * `idleFor` 永不返回。交给测试时钟后，能推进多少毫秒完全由测试决定，也才能验证
 * 「运行」「暂停」「冻结」这些行为。位图仍按旧实践手动 measure/layout/draw decorView。
 *
 * 覆盖：
 * - 渲染冒烟：六个状态都有非空像素、互不相同（THINK 3 点 vs CODE 4 点）；
 * - 尺寸夹取：10dp→24dp、100dp→48dp 与夹取边界逐像素一致，墨迹不超出画布且居中；
 * - animating = false：随时间逐像素不变，状态变化只排队、不被后台时钟偷偷推进；
 * - 系统「移除动画」：ANIMATOR_DURATION_SCALE = 0f 时即使 animating = true 也不跑帧循环，
 *   新状态立即生效；恢复 1f 后帧循环重新跑起来（ContentObserver 跟随设置变化）；
 * - respectReducedMotion = false 时忽略系统设置照常播放；
 * - 动画推进：animating = true + 正常倍率时推进时间后位图变化；
 * - 生命周期暂停/恢复：onStop 后位图冻结、onStart/onResume 后继续运动；
 * - 源码守卫：Canvas 渲染、无 AndroidView / rememberInfiniteTransition、尺寸夹取、
 *   单一 withFrameNanos 帧循环只存在于 key 为 running 的 LaunchedEffect 内、许可出处标注。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class CornerDotsCanvasTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val background = 0xFFFFFFFF.toInt()
    private val width = 320
    private val height = 320

    private val resolver: android.content.ContentResolver
        get() = ApplicationProvider.getApplicationContext<Context>().contentResolver

    private val animatorScaleUri: android.net.Uri
        get() = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)

    private val density: Float
        get() = rule.activity.resources.displayMetrics.density

    /**
     * 设置系统动画时长倍率并显式 notifyChange。
     *
     * Robolectric 的 ShadowSettings 会经 `ContentResolver.notifyChange(Settings.Global
     * .getUriFor(ANIMATOR_DURATION_SCALE), null)` 派发，ShadowContentResolver 再调用注册在
     * **精确 URI** 上的 ContentObserver（回调经主线程 Handler post，需要推进主线程消息队列）。
     * 这里显式 notifyChange 一次，模拟真实设备上设置变化后 ContentResolver 的广播。
     */
    private fun setAnimatorScale(scale: Float) {
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
        resolver.notifyChange(animatorScaleUri, null)
    }

    @Before
    fun setUp() {
        // ANIMATOR_DURATION_SCALE 在 Robolectric 进程里是静态影子状态：先清回默认 1f，
        // 避免上一个测试留下的 0f 影响本测试的初始读取。
        setAnimatorScale(1f)
        // 手动驱动帧时钟：无限帧循环不再和 Robolectric 的 idleFor 抢时间。
        rule.mainClock.autoAdvance = false
        advance(16)
    }

    @After
    fun tearDown() {
        setAnimatorScale(1f)
        advance(16)
    }

    /**
     * 推进测试时钟 [ms] 毫秒，并把主线程上排队的消息（ContentObserver 回调、生命周期观察者
     * 请求的重组等）交给主线程处理。帧循环本身由测试时钟驱动，`idle()` 里没有无限的
     * Choreographer 帧回调，不会卡住。
     */
    private fun advance(ms: Long) {
        // 把测试线程写入的 snapshot 状态（requested.value 等）立刻通知给 Recomposer 与绘制失效
        // 观察者，否则全局写入观察者要等下一次主线程空闲才派发，帧推进顺序会受到宿主机调度影响。
        Snapshot.sendApplyNotifications()
        // 按 16ms 一帧交错推进：测试时钟出一帧（重组/绘制）→ 让主线程把排队的任务跑掉
        // （AndroidUiDispatcher 上的 LaunchedEffect 协程 setState / pose 更新、ContentObserver 回调），
        // 下一帧再把效果里的 snapshot 写入画出来。不用无界的 idle()/waitForIdle()：
        // 帧循环跑着时它们可能永远等不到 idle。
        var remaining = ms
        while (remaining > 0L) {
            val step = minOf(FRAME_STEP_MS, remaining)
            rule.mainClock.advanceTimeBy(step)
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            Snapshot.sendApplyNotifications()
            remaining -= step
        }
        // 收尾两帧：效果里的状态写入（新的 pose / running=false 等）需要重组 + 重新录制显示列表。
        repeat(FRAME_FLUSH_FRAMES) {
            rule.mainClock.advanceTimeByFrame()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_STEP_MS))
        }
        Snapshot.sendApplyNotifications()
    }

    /** 把当前 decorView 按 320×320 手动测量/布局/绘制到白底位图（无模拟器环境的离屏渲染方式）。 */
    private fun draw(): Bitmap {
        val root = rule.activity.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, width, height)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(background)
        root.draw(Canvas(bmp))
        return bmp
    }

    private fun composeCornerDots(content: @Composable () -> Unit) {
        rule.setContent {
            CodaTheme {
                Surface(color = Color.White) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        content()
                    }
                }
            }
        }
        advance(INITIAL_SETTLE_MS)
    }

    // ------------------------------------------------------------ 像素工具

    private fun pixels(bmp: Bitmap): IntArray {
        val out = IntArray(bmp.width * bmp.height)
        bmp.getPixels(out, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return out
    }

    private fun inkCount(bmp: Bitmap): Int = pixels(bmp).count { it != background && (it ushr 24) != 0 }

    private fun assertSamePixels(
        message: String,
        expected: Bitmap,
        actual: Bitmap,
    ) {
        assertTrue("$message（位图尺寸不一致）", expected.width == actual.width && expected.height == actual.height)
        assertTrue(message, pixels(expected).contentEquals(pixels(actual)))
    }

    private fun assertDifferentPixels(
        message: String,
        a: Bitmap,
        b: Bitmap,
    ) {
        assertFalse("$message：两帧逐像素相同", pixels(a).contentEquals(pixels(b)))
    }

    /** 两帧之间不同的像素数（衡量位移幅度；0 表示逐像素相同）。 */
    private fun changedPixels(
        a: Bitmap,
        b: Bitmap,
    ): Int {
        val pa = pixels(a)
        val pb = pixels(b)
        var n = 0
        for (i in pa.indices) {
            if (pa[i] != pb[i]) n++
        }
        return n
    }

    /**
     * 模拟窗口可见性变化（`ViewRootImpl.performTraversals` 的做法）：
     * 更新共享的 `View.AttachInfo.mWindowVisibility`（[View.getWindowVisibility] 读它），
     * 再向窗口共享的 [ViewTreeObserver] 派发 `dispatchOnWindowVisibilityChange`。
     * 直接调 `view.dispatchWindowVisibilityChanged` 不会更新 AttachInfo，也不派发 VTO 监听。
     */
    private fun setWindowVisibility(visibility: Int) {
        val decor = rule.activity.window.decorView
        val attachInfoField = View::class.java.getDeclaredField("mAttachInfo")
        attachInfoField.isAccessible = true
        val attachInfo = attachInfoField.get(decor) ?: error("decorView 尚未 attach 到窗口")
        val windowVisibilityField = attachInfo.javaClass.getDeclaredField("mWindowVisibility")
        windowVisibilityField.isAccessible = true
        windowVisibilityField.setInt(attachInfo, visibility)
        val observer = decor.viewTreeObserver
        if (Build.VERSION.SDK_INT < 34) {
            // 低版本没有窗口监听：隐藏时没有绘制，重新可见时宿主先派发 pre-draw。
            if (visibility == View.VISIBLE) observer.dispatchOnPreDraw()
            return
        }
        val dispatch =
            ViewTreeObserver::class.java.getDeclaredMethod(
                "dispatchOnWindowVisibilityChange",
                Int::class.javaPrimitiveType,
            )
        dispatch.isAccessible = true
        dispatch.invoke(observer, visibility)
    }

    private data class Bounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = right - left + 1
        val height: Int get() = bottom - top + 1
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }

    private fun inkBounds(bmp: Bitmap): Bounds? {
        val px = pixels(bmp)
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = -1
        var bottom = -1
        for (y in 0 until bmp.height) {
            val row = y * bmp.width
            for (x in 0 until bmp.width) {
                if (px[row + x] != background) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        return if (right < 0) null else Bounds(left, top, right, bottom)
    }

    // ------------------------------------------------------------ 渲染冒烟

    @Test
    fun rendersNonEmptyPixelsForAllStates() {
        // 用系统「移除动画」的静态路径（phase 0 静态帧）逐个渲染六个状态：状态变化直接生效，
        // 不需要等帧循环跑到 seam（animating=false 时新状态只会排队）。
        setAnimatorScale(0f)
        val frames = mutableMapOf<CornerDotsState, IntArray>()
        val requested = mutableStateOf(CornerDotsState.DEFAULT)
        composeCornerDots {
            CornerDots(state = requested.value, animating = false, color = Color.Black)
        }
        for (state in CornerDotsState.values()) {
            requested.value = state
            advance(CHANGE_SETTLE_MS)
            val bmp = draw()
            val ink = inkCount(bmp)
            println("CORNER_DOTS_SMOKE state=$state ink=$ink")
            assertTrue("状态 $state 没有画到任何像素（ink=$ink）", ink > 20)
            frames[state] = pixels(bmp)
        }
        assertFalse(
            "THINK 与 CODE 的静态帧应不同（CODE 有 4 个点）",
            frames.getValue(CornerDotsState.THINK).contentEquals(frames.getValue(CornerDotsState.CODE)),
        )
        // 每个状态都应当与其它状态至少有一个像素的差别（否则说明状态没被绘制区分开）。
        val distinct =
            frames.values
                .map { it.toList() }
                .distinct()
                .size
        assertEquals("六个状态应有六个不同的静态帧", CornerDotsState.values().size, distinct)
    }

    @Test
    fun clampsSizeTo24To48DpAndCentersWithinBounds() {
        val requestedSize: MutableState<Dp> = mutableStateOf(10.dp)
        composeCornerDots {
            CornerDots(
                state = CornerDotsState.DEFAULT,
                size = requestedSize.value,
                color = Color.Black,
                animating = false,
            )
        }
        val tenDp = draw()
        requestedSize.value = 24.dp
        advance(CHANGE_SETTLE_MS)
        val minDp = draw()
        assertSamePixels("size = 10dp 应被夹到 24dp", minDp, tenDp)

        requestedSize.value = 100.dp
        advance(CHANGE_SETTLE_MS)
        val hugeDp = draw()
        requestedSize.value = 48.dp
        advance(CHANGE_SETTLE_MS)
        val maxDp = draw()
        assertSamePixels("size = 100dp 应被夹到 48dp", maxDp, hugeDp)
        assertDifferentPixels("24dp 与 48dp 的渲染应不同", minDp, maxDp)

        val minSide = 24f * density
        val maxSide = 48f * density
        val boundsMin = inkBounds(minDp)
        val boundsMax = inkBounds(maxDp)
        assertNotNull("24dp 应画出像素", boundsMin)
        assertNotNull("48dp 应画出像素", boundsMax)
        assertTrue(
            "24dp 的墨迹不应超出 24dp 画布：$boundsMin（画布 ${minSide}px）",
            boundsMin!!.width <= minSide + 1f && boundsMin.height <= minSide + 1f,
        )
        assertTrue(
            "48dp 的墨迹不应超出 48dp 画布：$boundsMax（画布 ${maxSide}px）",
            boundsMax!!.width <= maxSide + 1f && boundsMax.height <= maxSide + 1f,
        )
        // 画布在 Box 里居中、48×48 viewBox 在画布里居中；DEFAULT 姿态左右对称，
        // 所以墨迹包围盒中心应在画布中心（320x320 → 160,160）。
        val centerX = width / 2f
        val centerY = height / 2f
        assertTrue("24dp 应居中：$boundsMin", abs(boundsMin.centerX - centerX) <= 2f && abs(boundsMin.centerY - centerY) <= 2f)
        assertTrue("48dp 应居中：$boundsMax", abs(boundsMax.centerX - centerX) <= 2f && abs(boundsMax.centerY - centerY) <= 2f)
        assertTrue("48dp 的墨迹应明显大于 24dp：$boundsMax vs $boundsMin", boundsMax.width > boundsMin.width * 1.5f)
    }

    // ------------------------------------------------------------ 静止帧与暂停

    @Test
    fun animatingFalseStaysStaticAndQueuesStateWithoutBackgroundClock() {
        val requested = mutableStateOf(CornerDotsState.THINK)
        composeCornerDots {
            CornerDots(state = requested.value, animating = false, color = Color.Black)
        }
        val first = draw()
        assertTrue("CornerDots 应真的画出了像素", inkCount(first) > 20)
        advance(300)
        val second = draw()
        assertSamePixels("animating = false 时位图不得随时间变化（无后台时钟）", first, second)

        // 暂停期间的新状态只排队、等帧循环跑到 seam 才切换；不应有帧循环被偷偷拉起来。
        requested.value = CornerDotsState.CODE
        advance(300)
        val third = draw()
        assertSamePixels("animating = false 时新状态要等帧循环推进才算，静止位图不应变化", first, third)
    }

    // ------------------------------------------------------------ 系统「移除动画」

    @Test
    fun systemReducedMotionKeepsStaticFrameAndAppliesStateImmediately() {
        // 组合前就把系统动画时长倍率设为 0（「移除动画」），初始读取就应得到 reduced。
        setAnimatorScale(0f)
        val requested = mutableStateOf(CornerDotsState.THINK)
        composeCornerDots {
            CornerDots(
                state = requested.value,
                animating = true,
                respectReducedMotion = true,
                color = Color.Black,
            )
        }
        val think = draw()
        assertTrue("移除动画时也应画出静态帧", inkCount(think) > 20)
        // animating = true 但 reduced motion：不得有帧循环推进。
        advance(300)
        assertSamePixels("移除动画时即使 animating = true 也不得跑帧循环", think, draw())

        // 状态变化立即生效（静态帧直接切换，THINK 3 点 → CODE 4 点）。
        requested.value = CornerDotsState.CODE
        advance(CHANGE_SETTLE_MS)
        val code = draw()
        assertDifferentPixels("移除动画时状态变化应立即生效（THINK → CODE）", think, code)
        advance(300)
        assertSamePixels("移除动画时静态帧保持不变", code, draw())

        // 系统设置恢复为 1f 后，ContentObserver 应把 reduced 关掉并让帧循环重新跑起来。
        setAnimatorScale(1f)
        advance(CHANGE_SETTLE_MS)
        val afterToggle = draw()
        advance(300)
        val later = draw()
        assertDifferentPixels("系统恢复动画后帧循环应重新跑起来（对比静态 CODE 帧）", code, later)
        assertDifferentPixels("恢复后应持续运动", afterToggle, later)
    }

    @Test
    fun respectReducedMotionFalseIgnoresSystemSetting() {
        setAnimatorScale(0f)
        composeCornerDots {
            CornerDots(
                state = CornerDotsState.THINK,
                animating = true,
                respectReducedMotion = false,
                color = Color.Black,
            )
        }
        val first = draw()
        advance(300)
        val second = draw()
        assertDifferentPixels("respectReducedMotion = false 时忽略系统移除动画，照常播放", first, second)
    }

    @Test
    fun systemReduceMotionHelperReadsAndFollowsSettings() {
        // 纯函数 + 纯读取：0f 视为 reduced，其余（含负数、分数）不是。
        assertTrue(isReducedMotionFromScale(0f))
        assertTrue(isReducedMotionFromScale(-0f))
        assertFalse(isReducedMotionFromScale(0.5f))
        assertFalse(isReducedMotionFromScale(1f))
        assertFalse(isReducedMotionFromScale(10f))

        setAnimatorScale(1f)
        assertEquals(1f, readAnimatorDurationScale(resolver), 0f)
        assertFalse(isReducedMotionFromScale(readAnimatorDurationScale(resolver)))

        setAnimatorScale(0f)
        assertEquals(0f, readAnimatorDurationScale(resolver), 0f)
        assertTrue(isReducedMotionFromScale(readAnimatorDurationScale(resolver)))

        setAnimatorScale(0.25f)
        assertEquals(0.25f, readAnimatorDurationScale(resolver), 0f)
        assertFalse(isReducedMotionFromScale(readAnimatorDurationScale(resolver)))

        setAnimatorScale(1f)
    }

    // ------------------------------------------------------------ 动画推进

    /** 观察真正发布的姿态，而不是拿屏外像素为空来推断时钟已停。 */
    private fun observePoses(block: (List<List<CornerDotSample>>) -> Unit) {
        val poses = mutableListOf<List<CornerDotSample>>()
        val observer =
            Snapshot.registerApplyObserver { changes, _ ->
                for (change in changes) {
                    val value = (change as? MutableState<*>)?.value as? List<*> ?: continue
                    if (value.firstOrNull() is CornerDotSample) poses += value.filterIsInstance<CornerDotSample>()
                }
            }
        try {
            block(poses)
        } finally {
            observer.dispose()
        }
    }

    @Test
    fun scrolledOutRowFreezesAndResumesAtSingleClockSpeedThenDisposes() {
        val scroll = ScrollState(0)
        val mounted = mutableStateOf(true)
        val playing = mutableStateOf(true)
        observePoses { poses ->
            composeCornerDots {
                // 子项滚出 48dp 的滚动容器时仍在窗口内且不离开组合。
                Column(Modifier.height(48.dp).verticalScroll(scroll)) {
                    if (mounted.value) CornerDots(CornerDotsState.THINK, animating = playing.value)
                    Spacer(Modifier.height(96.dp))
                }
            }
            advance(160)
            assertTrue(poses.isNotEmpty())
            repeat(2) {
                scroll.dispatchRawDelta(scroll.maxValue.toFloat())
                advance(FRAME_STEP_MS)
                assertEquals("已完全滚出 48dp 容器", 0, inkCount(draw()))
                advance(CHANGE_SETTLE_MS)
                val paused = poses.size
                advance(320)
                assertEquals("滚出容器的行不应继续发布姿态", paused, poses.size)
                scroll.dispatchRawDelta(-scroll.maxValue.toFloat())
                // 时钟已停，手动派发一次布局/绘制让 Robolectric 报告重新进入视口。
                advance(FRAME_STEP_MS)
                assertTrue("滚回后应看见静止姿态", inkCount(draw()) > 0)
                advance(CHANGE_SETTLE_MS)
                val resumed = poses.size
                assertTrue(resumed > paused)
                advance(160)
                assertEquals("每帧只推进一次", 10 + FRAME_FLUSH_FRAMES, poses.size - resumed)
            }
            // 首帧只记时，不补算暂停期间；若恢复后有两份时钟，姿态会提前。
            val expected = CornerDotsMachine(initial = CornerDotsState.THINK)
            repeat(poses.size) { expected.step(FRAME_STEP_MS / 1000.0) }
            assertEquals(expected.currentPose(), poses.last())

            playing.value = false
            advance(CHANGE_SETTLE_MS)
            val stopped = poses.size
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            advance(160)
            assertEquals("生命周期不能复活显式暂停的时钟", stopped, poses.size)
            playing.value = true
            advance(160)
            assertTrue(poses.size > stopped)
            mounted.value = false
            advance(CHANGE_SETTLE_MS)
            val disposed = poses.size
            setWindowVisibility(View.INVISIBLE)
            setWindowVisibility(View.VISIBLE)
            advance(320)
            assertEquals("离开组合后不能有遗留时钟", disposed, poses.size)
        }
    }

    @Test
    fun detachedOrHiddenHostCannotKeepClockAlive() {
        val parent = rule.activity.window.decorView as ViewGroup
        val host = View(rule.activity)
        // 宿主挂载状态与组合寿命分开控制，覆盖离窗时组合仍保留的情况。
        composeCornerDots {
            CompositionLocalProvider(LocalView provides host) {
                CornerDots(CornerDotsState.THINK, color = Color.Black)
            }
        }
        val still = draw()
        advance(160)
        assertSamePixels("未挂载", still, draw())
        try {
            parent.addView(host, 1, 1)
            advance(160)
            val attached = draw()
            assertDifferentPixels("挂载后启动", still, attached)
            host.visibility = View.INVISIBLE
            advance(CHANGE_SETTLE_MS)
            val hidden = draw()
            advance(160)
            assertSamePixels("宿主不可见", hidden, draw())
            host.visibility = View.VISIBLE
            host.viewTreeObserver.dispatchOnPreDraw()
            advance(160)
            assertDifferentPixels("宿主恢复可见", hidden, draw())
            parent.removeView(host)
            advance(CHANGE_SETTLE_MS)
            val detached = draw()
            advance(160)
            assertSamePixels("离窗", detached, draw())
            parent.addView(host, 1, 1)
            advance(160)
            assertDifferentPixels("重新挂载", detached, draw())
        } finally {
            parent.removeView(host)
        }
    }

    @Test
    fun enablingReducedMotionMidHubCommitsTargetAndStopsClock() {
        val requested = mutableStateOf(CornerDotsState.SEARCH)
        observePoses { poses ->
            composeCornerDots { CornerDots(requested.value) }
            requested.value = CornerDotsState.CODE
            // SEARCH 在约 333ms 到达首个 seam；收拢途中必须走 M3 Standard fastSpatial。
            advance(320)
            val hub = TargetBasedAnimation(spring(0.9f, 1400f), Float.VectorConverter, 0f, 1f)
            val expected =
                CornerDotsMachine(
                    initial = CornerDotsState.SEARCH,
                    outDuration = hub.durationNanos / 1e9,
                    hubEasing = { t -> hub.getValueFromNanos((t * hub.durationNanos).toLong()).toDouble() },
                )
            expected.setState(CornerDotsState.CODE)
            repeat(poses.size) { expected.step(FRAME_STEP_MS / 1000.0) }
            assertEquals(CornerDotsTransitionPhase.OUT, expected.transitionPhase)
            assertEquals(expected.currentPose(), poses.last())
            setAnimatorScale(0f)
            advance(CHANGE_SETTLE_MS)
            assertEquals(CornerDotsMachine(initial = CornerDotsState.CODE).currentPose(), poses.last())
            val count = poses.size
            advance(320)
            assertEquals(count, poses.size)
            setAnimatorScale(1f)
            advance(160)
            assertTrue(poses.size > count)
        }
    }

    @Test
    fun animationAdvancesWhileAnimatingTrue() {
        // @Before 已把 ANIMATOR_DURATION_SCALE 置为 1f；Activity 处于 RESUMED、窗口可见。
        composeCornerDots {
            CornerDots(state = CornerDotsState.THINK, animating = true, color = Color.Black)
        }
        val first = draw()
        assertTrue("应画出像素", inkCount(first) > 20)
        advance(300)
        val second = draw()
        assertDifferentPixels("animating = true 时帧循环应推进姿态（位图随时间变化）", first, second)
    }

    @Test
    fun lifecycleStopPausesAndStartResumes() {
        composeCornerDots {
            CornerDots(state = CornerDotsState.THINK, animating = true, color = Color.Black)
        }
        val moving = draw()
        advance(300)
        assertDifferentPixels("活性态下帧循环应在跑", moving, draw())

        // 退到 STOPPED：帧循环必须停止，画面冻结在当前帧。
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        advance(CHANGE_SETTLE_MS)
        val pausedFirst = draw()
        advance(300)
        val pausedLater = draw()
        assertSamePixels("onStop 后应停在当前帧（无帧循环）", pausedFirst, pausedLater)

        // 重新 RESUMED：帧循环恢复，画面继续变化。
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        advance(CHANGE_SETTLE_MS)
        val resumedFirst = draw()
        advance(300)
        val resumedLater = draw()
        assertDifferentPixels("onStart/onResume 后帧循环应重新跑起来", resumedFirst, resumedLater)
        assertDifferentPixels("恢复后应继续推进（相对暂停时的冻结帧）", pausedFirst, resumedLater)
    }

    @Test
    @Config(sdk = [26, 33, 34, 35])
    fun windowInvisiblePausesFrameLoopAndResumesWithoutStackingClock() {
        val playing = mutableStateOf(false)
        composeCornerDots {
            CornerDots(state = CornerDotsState.THINK, animating = playing.value, color = Color.Black)
        }
        val stopped = draw()
        setWindowVisibility(View.INVISIBLE)
        advance(CHANGE_SETTLE_MS)
        setWindowVisibility(View.VISIBLE)
        advance(CHANGE_SETTLE_MS)
        assertSamePixels("调用方暂停优先于窗口恢复", stopped, draw())
        playing.value = true
        // 让循环先跑起来，并记下一帧（16ms 测试时钟步进）的正常位移量，作为「没有叠加时钟」的基准。
        advance(200)
        val visibleFirst = draw()
        advance(FRAME_STEP_MS)
        val visibleNext = draw()
        assertDifferentPixels("窗口可见时帧循环应在跑", visibleFirst, visibleNext)
        val oneStepPixels = changedPixels(visibleFirst, visibleNext)
        assertTrue("正常一帧应有像素变化", oneStepPixels > 0)

        // 窗口不可见（离窗 / 被遮挡）：帧循环必须停止，画面冻结在当前帧。
        setWindowVisibility(View.INVISIBLE)
        advance(CHANGE_SETTLE_MS)
        val hiddenFirst = draw()
        advance(1000)
        val hiddenLater = draw()
        assertSamePixels("窗口不可见后应停在当前帧（帧循环停止）", hiddenFirst, hiddenLater)

        // 窗口恢复可见：帧循环重新启动、继续推进；并且不把暂停的 1s 累计进动画时钟
        // （恢复后的第一帧位移应与正常一帧同量级，而不是一次大跳；也不会出现两份循环叠加）。
        setWindowVisibility(View.VISIBLE)
        advance(FRAME_STEP_MS)
        val resumedFirst = draw()
        assertDifferentPixels("窗口恢复可见后帧循环应重新跑起来", hiddenFirst, resumedFirst)
        val resumePixels = changedPixels(hiddenFirst, resumedFirst)
        assertTrue(
            "恢复后第一帧的位移应与正常一帧同量级（resume=$resumePixels, oneStep=$oneStepPixels），" +
                "不应把不可见期间的时间叠加进时钟",
            resumePixels <= oneStepPixels * 4 + 8,
        )

        // 继续推进：循环只有一份（不会越跑越快 / 叠加时钟），画面持续变化。
        advance(200)
        val later = draw()
        assertDifferentPixels("恢复后应持续推进", resumedFirst, later)
        val laterStep = changedPixels(resumedFirst, later)
        assertTrue(
            "恢复后持续运动的位移不应异常放大（laterStep=$laterStep）",
            laterStep <= (oneStepPixels + 1) * 16,
        )
    }

    // ------------------------------------------------------------ 源码守卫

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
    private fun withoutComments(text: String): String {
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

    @Test
    fun sourceGuardCanvasOnlyManualLoopAndLicense() {
        val path = "app/src/main/java/com/coda/mobileui/ui/CornerDotsCanvas.kt"
        val text = source(path)
        assertNotNull("找不到 $path", text)
        val code = withoutComments(text!!)

        // 只画 Canvas：不新增 View / AndroidView，不用 Compose 的无限动画时钟。
        assertTrue("必须使用 Compose Canvas 绘制", Regex("""\bCanvas\s*\(""").containsMatchIn(code))
        listOf(
            "AndroidView",
            "rememberInfiniteTransition",
            "infiniteRepeatable",
            "animateFloatAsState",
            "Animatable",
            "View(",
            "delay(",
        ).forEach { banned ->
            assertFalse("CornerDotsCanvas.kt 不应使用 $banned", code.contains(banned))
        }

        // 手动帧循环：withFrameNanos 只出现一次，且在 key 为 running 的 LaunchedEffect 里，
        // !running 时直接返回（running 为 false 时协程根本不启动，没有后台时钟）。
        assertEquals(
            "withFrameNanos 只应出现一次（唯一的手动帧循环）",
            1,
            Regex("""withFrameNanos\s*[({]""").findAll(code).count(),
        )
        val gatedLoop =
            Regex(
                """LaunchedEffect\(machine,\s*window,\s*running\)\s*\{\s*if\s*\(!running\)\s*return@LaunchedEffect[\s\S]*?withFrameNanos\s*[({]""",
            )
        assertTrue(
            "帧循环必须随窗口和运行状态取消，并在 !running 时提前返回",
            gatedLoop.containsMatchIn(code),
        )
        assertTrue(code.contains("animating && resumed && inViewport && !reducedMotion"))
        assertTrue(code.contains("val running = enabled && window.visible"))
        assertTrue(code.contains("Build.VERSION.SDK_INT >= 34"))
        assertTrue(code.contains("view.isAttachedToWindow && view.isShown"))
        assertTrue(code.contains("observer.removeOnPreDrawListener"))

        // 尺寸：常量 24 / 48dp，默认 24dp，夹到区间内；按 48×48 viewBox 居中缩放。
        assertTrue(
            Regex("""const val CORNER_DOTS_MIN_SIZE_DP: Float = 24f""").containsMatchIn(code),
        )
        assertTrue(
            Regex("""const val CORNER_DOTS_MAX_SIZE_DP: Float = 48f""").containsMatchIn(code),
        )
        assertTrue(
            "size 必须用 coerceIn 夹到 24..48dp",
            Regex("""size\.coerceIn\(\s*CORNER_DOTS_MIN_SIZE_DP\.dp\s*,\s*CORNER_DOTS_MAX_SIZE_DP\.dp\s*\)""")
                .containsMatchIn(code),
        )
        assertTrue("48×48 viewBox 常量", Regex("""CORNER_DOTS_VIEWBOX\s*=\s*48f""").containsMatchIn(code))
        assertTrue("椭圆用 drawOval 绘制", code.contains("drawOval("))
        assertTrue(
            "颜色 alpha 乘以样本不透明度",
            code.contains("color.copy(alpha = color.alpha * sample.opacity.toFloat())"),
        )
        assertTrue("跳过 opacity <= 0 的样本", code.contains("if (sample.opacity <= 0.0) continue"))

        // 签名：保持与 stub 完全一致（含参数默认值）。
        val params = code.substringAfter("fun CornerDots(").substringBefore(")")
        listOf(
            "state: CornerDotsState",
            "modifier: Modifier = Modifier",
            "size: Dp = 24.dp",
            "color: Color = LocalContentColor.current",
            "transitionMode: CornerDotsTransitionMode = CornerDotsTransitionMode.HUB",
            "respectReducedMotion: Boolean = true",
            "animating: Boolean = true",
            "speed: Float = 1f",
        ).forEach { expected ->
            assertTrue("CornerDots 参数应包含 `$expected`，实际：$params", params.contains(expected))
        }

        // 状态机与参数同步。
        assertTrue("remember CornerDotsMachine", code.contains("CornerDotsMachine("))
        assertTrue("state 变化调用 machine.setState", code.contains("machine.setState(state)"))
        assertTrue("同步 speed", code.contains("machine.setSpeed("))
        assertTrue("同步 transitionMode", code.contains("machine.setTransitionMode("))
        assertTrue("帧循环里 step + 刷新 pose", code.contains("machine.step(dt)") && code.contains("pose = machine.currentPose()"))

        // 生命周期 / 窗口可见性 / 系统减少动画（ContentObserver 跟随变化）。
        assertTrue("使用 LocalLifecycleOwner", code.contains("LocalLifecycleOwner"))
        assertTrue("使用 LifecycleEventObserver", code.contains("LifecycleEventObserver"))
        assertTrue("监听 ON_START", code.contains("Lifecycle.Event.ON_START"))
        assertTrue("监听 ON_STOP", code.contains("Lifecycle.Event.ON_STOP"))
        assertTrue("生命周期 ≥ STARTED", code.contains("isAtLeast(Lifecycle.State.STARTED)"))
        assertTrue("读 windowVisibility", code.contains("windowVisibility == View.VISIBLE"))
        assertTrue("用 ViewTreeObserver 跟随窗口可见性变化", code.contains("OnWindowVisibilityChangeListener"))
        assertTrue("读系统 ANIMATOR_DURATION_SCALE", code.contains("Settings.Global.ANIMATOR_DURATION_SCALE"))
        assertTrue("注册 ContentObserver", code.contains("registerContentObserver("))
        assertTrue("注销 ContentObserver", code.contains("unregisterContentObserver("))
        assertTrue(
            "ContentObserver 注册在精确 URI 上（notifyForDescendants = false）",
            code.contains("Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)"),
        )
        assertTrue("reducedMotion 由 respectReducedMotion 门控", code.contains("respectReducedMotion && systemReducedMotion"))
        assertTrue("向状态机同步 reducedMotion", code.contains("machine.setReducedMotion(reducedMotion)"))

        // 许可与出处标注（检查原文，含注释）。
        listOf(
            "sentacraft/corner-dots",
            "MIT",
            "SentaCraft",
            "Anthropic",
            "Copyright (c) 2026 SentaCraft",
        ).forEach { word ->
            assertTrue("文件头许可标注应包含 `$word`", text.contains(word))
        }
        assertTrue("说明不包含 Anthropic 资产", text.contains("不包含任何 Anthropic 资产"))
    }

    private companion object {
        /** 初始组合 + 首批帧（16ms 一帧）的稳定时间。 */
        const val INITIAL_SETTLE_MS = 48L

        /** 外部状态写入 → 快照通知 → 重组 → 副作用 → 重绘 的有界推进时间。 */
        const val CHANGE_SETTLE_MS = 96L

        /** 每帧推进的毫秒数（Compose 测试时钟的帧间隔 16ms）。 */
        const val FRAME_STEP_MS = 16L

        /** 推进结束后额外冲刷的帧数（让效果里的状态写入完成重组与重绘）。 */
        const val FRAME_FLUSH_FRAMES = 2
    }
}
