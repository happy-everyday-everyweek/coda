package com.coda.mobileui.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/*
 * corner-dots 的 Compose Canvas 渲染层（#1137）。
 *
 * 出处与许可：
 * - 依据 sentacraft/corner-dots（https://github.com/sentacraft/corner-dots）的独立 Kotlin
 *   重实现，原项目为 MIT 许可（Copyright (c) 2026 SentaCraft，见仓库 LICENSE）。
 * - 不包含任何 Anthropic 资产（无 Claude 图标、字体、私有资源或源码），也不搬运 JS/SVG
 *   DOM 绘制代码：这里只用 Compose 的 Canvas 按 48×48 viewBox 等比缩放画椭圆点，
 *   不新增 View。
 *
 * 帧循环：不用 rememberInfiniteTransition，而是由本文件自己用 withFrameNanos 手动驱动
 * CornerDotsMachine。循环只在「running」为真时存在：animating && 生命周期 ≥ STARTED &&
 * 已挂载且窗口和画布可见 && 未处于系统「移除动画」。任一条件不满足时协程直接结束，没有任何后台时钟，
 * 停在当前帧；条件恢复后重新起循环（首帧只记时间戳，不推进）。
 */

/** 组件允许的尺寸区间（dp）：24–48dp 可调，超出范围的输入会被夹到区间内。 */
const val CORNER_DOTS_MIN_SIZE_DP: Float = 24f
const val CORNER_DOTS_MAX_SIZE_DP: Float = 48f

/** 48×48 viewBox 的边长，点样本的坐标与半径都以它为基准。 */
private const val CORNER_DOTS_VIEWBOX = 48f

/** 单帧最多推进的秒数（与参考实现的 `Math.min(0.1, dt)` 一致，防止切后台回来跳帧）。 */
private const val CORNER_DOTS_MAX_FRAME_SECONDS = 0.1

/**
 * corner-dots 六态加载指示器（Compose Canvas）。
 *
 * - [state]：当前语义状态；变化时经 [CornerDotsMachine] 的 hub 过渡切换（`cut` 模式直接切）。
 * - [size]：24–48dp，默认 24dp；按 48×48 viewBox 等比缩放并居中。
 * - [color]：默认取 [LocalContentColor]（`currentColor` 语义，主题 neutral）。
 * - [respectReducedMotion]：系统「移除动画」（ANIMATOR_DURATION_SCALE == 0）开启时显示
 *   静态帧，状态切换直接生效；跟随系统设置变化。false 时忽略系统设置、照常播放。
 * - [animating]：调用方显式暂停开关；false 时不跑帧循环，停在当前帧。
 * - [speed]：播放倍率（循环与过渡都乘它）；非正数 / 非有限值按 1 处理。
 * - 不可见 / 离窗时（生命周期低于 STARTED、窗口不可见或滚出视口）自动暂停帧循环，恢复后继续。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun CornerDots(
    state: CornerDotsState,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    color: Color = LocalContentColor.current,
    transitionMode: CornerDotsTransitionMode = CornerDotsTransitionMode.HUB,
    respectReducedMotion: Boolean = true,
    animating: Boolean = true,
    speed: Float = 1f,
) {
    // 非正 / 非有限（NaN、Infinity）的倍率退回 1；过小的值由 machine.setSpeed 抬到 0.05。
    val safeSpeed = if (speed.isFinite() && speed > 0f) speed.toDouble() else 1.0
    val hubSpec = CodaMotion.fastSpatialSpec<Float>()
    val machine =
        remember(hubSpec) {
            // 直接按状态机时钟采样，不再启动第二个动画循环；暂停、调速、减少动画仍由原时钟控制。
            val hub = TargetBasedAnimation(hubSpec, Float.VectorConverter, 0f, 1f)
            val seconds = hub.durationNanos / 1e9
            CornerDotsMachine(
                initial = state,
                speed = safeSpeed,
                transitionMode = transitionMode,
                outDuration = seconds,
                inDuration = seconds,
                hubEasing = { t -> hub.getValueFromNanos((t * hub.durationNanos).toLong()).coerceIn(0f, 1f).toDouble() },
            )
        }
    var pose by remember(machine) { mutableStateOf(machine.currentPose()) }

    // ---- 系统「移除动画」：Settings.Global.ANIMATOR_DURATION_SCALE == 0 视为 reduced ----
    val systemReducedMotion = rememberSystemReducedMotion()
    val reducedMotion = respectReducedMotion && systemReducedMotion

    // 参数同步：speed / transitionMode 变化时更新状态机（transitionMode 只影响下一次过渡），
    // 并把当前姿态刷到界面（静止帧可能因 reducedMotion 切换而立刻变化）。
    LaunchedEffect(machine, speed, transitionMode) {
        machine.setSpeed(safeSpeed)
        machine.setTransitionMode(transitionMode)
        pose = machine.currentPose()
    }

    // reducedMotion 跟随系统设置与 respectReducedMotion 变化。开启时状态机立刻切到静态帧
    // （phase 0、loop、清空队列，排队的下一状态直接生效）；关闭时恢复动画语义，由循环继续推进。
    LaunchedEffect(machine, reducedMotion) {
        machine.setReducedMotion(reducedMotion)
        pose = machine.currentPose()
    }

    // 状态变化：reducedMotion 时 setState 直接显示新状态的静态帧；动画模式下排队到下一个
    // seam 再经 hub / cut 过渡（过渡本身由帧循环的 step 推进）。
    LaunchedEffect(machine, state) {
        machine.setState(state)
        pose = machine.currentPose()
    }

    // ---- 播放条件：调用方开关 && 生命周期 ≥ STARTED && 窗口可见 && 未处于移除动画 ----
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START,
                    Lifecycle.Event.ON_RESUME,
                    -> resumed = true

                    Lifecycle.Event.ON_STOP,
                    Lifecycle.Event.ON_DESTROY,
                    -> resumed = false

                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        // 注册时再读一次，覆盖「观察者注册前状态已经变了」的竞态。
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // verticalScroll 不会销毁屏外行。boundsInWindow 会裁剪到滚动容器等祖先的可见区域。
    var inViewport by remember { mutableStateOf(false) }
    val view = LocalView.current
    val window = remember(view) { CornerDotsWindow(view) }
    val enabled = animating && resumed && inViewport && !reducedMotion
    if (enabled) {
        DisposableEffect(window) {
            window.start()
            onDispose { window.stop() }
        }
    }
    val running = enabled && window.visible

    // 只有一个时钟；每次恢复先记时间戳，不补算暂停时长。
    LaunchedEffect(machine, window, running) {
        if (!running) return@LaunchedEffect
        var last: Long? = null
        while (true) {
            withFrameNanos { now ->
                // API 26–33 窗口隐藏时可能没有下一次 pre-draw：在推进前再查一次，
                // 触发取消；恢复只靠宿主回调，不在隐藏期间靠帧时钟轮询。
                if (!window.refresh()) {
                    last = null
                    return@withFrameNanos
                }
                last?.let { previous ->
                    val dt = ((now - previous) / 1e9).coerceIn(0.0, CORNER_DOTS_MAX_FRAME_SECONDS)
                    machine.step(dt)
                    pose = machine.currentPose()
                }
                last = now
            }
        }
    }

    // size 夹到 24–48dp；Canvas 默认画满 48×48 viewBox 并居中缩放。
    val clampedSize = size.coerceIn(CORNER_DOTS_MIN_SIZE_DP.dp, CORNER_DOTS_MAX_SIZE_DP.dp)
    Canvas(
        modifier =
            modifier.size(clampedSize).onGloballyPositioned { coordinates ->
                inViewport = coordinates.isAttached && !coordinates.boundsInWindow().isEmpty
            },
    ) { drawCornerDotsPose(pose, color) }
}

/**
 * 把姿态（48×48 viewBox 里的椭圆样本）画到 [DrawScope] 上。
 *
 * 等比缩放：`side = min(width, height)`、`scale = side / 48`，把 48×48 viewBox 居中；
 * 每个样本画成椭圆，颜色用 [color] 乘以样本不透明度（跳过不透明度 ≤ 0 的点）。
 * 画序按传入顺序：machine 的 [CornerDotsMachine.currentPose] 已按 rx 升序排好，
 * 大的 / 近处的点后画、盖在上面（与参考实现按文档顺序绘制一致）。
 */
internal fun DrawScope.drawCornerDotsPose(
    pose: List<CornerDotSample>,
    color: Color,
) {
    val side = minOf(size.width, size.height)
    if (side <= 0f) return
    val scale = side / CORNER_DOTS_VIEWBOX
    // viewBox 的原点放哪里：把 48×48 的 viewBox 在画布里居中。
    val originX = (size.width - side) / 2f
    val originY = (size.height - side) / 2f
    for (sample in pose) {
        if (sample.opacity <= 0.0) continue
        val rx = sample.rx.coerceAtLeast(0.0).toFloat()
        val ry = sample.ry.coerceAtLeast(0.0).toFloat()
        if (rx <= 0f && ry <= 0f) continue
        val left = originX + ((sample.cx - sample.rx) * scale).toFloat()
        val top = originY + ((sample.cy - sample.ry) * scale).toFloat()
        val width = (2.0 * sample.rx * scale).toFloat()
        val height = (2.0 * sample.ry * scale).toFloat()
        drawOval(
            color = color.copy(alpha = color.alpha * sample.opacity.toFloat()),
            topLeft = Offset(left, top),
            size = Size(width, height),
        )
    }
}

/**
 * 系统是否处于「移除动画」：Settings.Global.ANIMATOR_DURATION_SCALE == 0f。
 *
 * 首次组合时读一次，并通过 ContentObserver（注册在
 * `Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)` 这个精确 URI 上，
 * notifyForDescendants = false）跟随设置变化；组合离开时注销。
 * 读取失败（个别机型/受限环境）按未开启处理。
 */
@Composable
internal fun rememberSystemReducedMotion(): Boolean {
    val context = LocalContext.current
    val resolver = context.contentResolver
    var reduced by remember(resolver) { mutableStateOf(isReducedMotionFromScale(readAnimatorDurationScale(resolver))) }
    DisposableEffect(resolver) {
        // 回调经主线程 Handler 派发（设置变化由系统广播触发，可能来自 binder 线程）。
        val handler = Handler(Looper.getMainLooper())
        val observer =
            object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    super.onChange(selfChange)
                    reduced = isReducedMotionFromScale(readAnimatorDurationScale(resolver))
                }
            }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        // 注册与首次读取之间可能已经变过，补读一次对齐。
        reduced = isReducedMotionFromScale(readAnimatorDurationScale(resolver))
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced
}

/** 读系统动画时长倍率；缺失或读取失败时按默认 1f 处理。 */
internal fun readAnimatorDurationScale(resolver: ContentResolver): Float =
    runCatching {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)

/** 系统动画时长倍率为 0（「移除动画」）即视为 reduced motion。 */
internal fun isReducedMotionFromScale(scale: Float): Boolean = scale == 0f

/** 监听宿主 View，而不是依赖窗口焦点（分屏或弹窗时失焦仍可见）。重挂时须换用新的视图树。 */
private class CornerDotsWindow(
    private val view: View,
) : View.OnAttachStateChangeListener {
    var visible by mutableStateOf(false)
        private set

    private var unregister: (() -> Unit)? = null

    fun start() {
        view.addOnAttachStateChangeListener(this)
        if (view.isAttachedToWindow) onViewAttachedToWindow(view)
    }

    fun stop() {
        view.removeOnAttachStateChangeListener(this)
        onViewDetachedFromWindow(view)
    }

    fun refresh(): Boolean {
        visible = view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE
        return visible
    }

    override fun onViewAttachedToWindow(v: View) {
        val observer = v.viewTreeObserver
        // API 26–33 恢复可见时由首个 pre-draw 唤醒；也覆盖宿主/祖先 View 从隐藏恢复。
        val preDraw =
            ViewTreeObserver.OnPreDrawListener {
                if (!visible) refresh()
                true
            }
        observer.addOnPreDrawListener(preDraw)
        val removeWindowListener =
            if (Build.VERSION.SDK_INT >= 34) {
                Api34.listen(observer) { refresh() }
            } else {
                null
            }
        unregister = {
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(preDraw)
                removeWindowListener?.invoke()
            }
        }
        refresh()
    }

    override fun onViewDetachedFromWindow(v: View) {
        unregister?.invoke()
        unregister = null
        visible = false
    }

    // 不让低版本加载含 API 34 专属接口的代码（包括注销路径）。
    @RequiresApi(34)
    private object Api34 {
        fun listen(
            observer: ViewTreeObserver,
            refresh: () -> Unit,
        ): () -> Unit {
            val listener = ViewTreeObserver.OnWindowVisibilityChangeListener { refresh() }
            observer.addOnWindowVisibilityChangeListener(listener)
            return { observer.removeOnWindowVisibilityChangeListener(listener) }
        }
    }
}
