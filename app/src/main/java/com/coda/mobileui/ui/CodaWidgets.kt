package com.coda.mobileui.ui

import android.content.Context
import android.util.Log
import androidx.compose.animation.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.Motion
import com.coda.mobileui.PaletteState
import com.coda.mobileui.PaletteSwatchGeometry
import com.coda.mobileui.UsageHeatmapView
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.CodaExtras
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PixelGrid
import com.coda.mobileui.heatCellFor
import com.coda.mobileui.hitCell
import com.coda.mobileui.personal.CodaBotProfile
import com.coda.mobileui.quantileLeveler
import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Calendar
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/*
 * 自定义控件迁移到 Jetpack Compose（#1136）。
 *
 * 这里放一组 Canvas 组件：点阵加载指示器（[LatticeLoader]）、任务状态标记（[StatusMark]）、
 * 发送模式条（[SendModeStrip]）、模型强度滑杆（[StrengthSlider]）、三段弧色块（[PaletteSwatch]）、
 * 活跃度热力图（[UsageHeatmap]）与进度日志（[ProgressLog]）。宠物相关拆到 CodaPetWidgets.kt，
 * Markdown 输入框拆到 CodaMarkdownEditor.kt，避免单个文件过长。
 *
 * 约定：
 * - 颜色一律取 MaterialTheme.colorScheme（CodaTheme 已把种子色色板 / 动态取色 / 预设主色
 *   映射进 ColorScheme），不再读 XML 主题属性；
 * - 动画时长沿用 [Motion] 的三档，缓动对齐 View 时代用过的 PathInterpolator 曲线；
 * - 尺寸用 dp、字号用 sp（跟随系统 fontScale，与 BaseActivity 的字体档位一致）。
 */

/** Material3 standard 曲线 cubic-bezier(.2, 0, 0, 1)，与 View 版 PathInterpolator 同曲线。 */
internal val MotionM3: CubicBezierEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

// ---------------------------------------------------------------------------------------------
// LatticeLoader：3x3 点阵脉冲
// ---------------------------------------------------------------------------------------------

/**
 * 点阵脉冲的几何与节奏常量（与旧 LatticeLoaderView 一致，纯值便于测试/复用）。
 *
 * 与旧 View 一样，[D_MS] / [CYCLE_MS] 是 Float 毫秒量级参与相位回卷：单格错相 108ms、
 * 全程 864ms。
 */
internal object LatticeTiming {
    /** orbit 图案：按行主序的每格序号，-1 为洞（不参与动画）。 */
    val cells: IntArray = intArrayOf(0, 1, 2, 7, -1, 3, 6, 5, 4)

    /**
     * 时钟一圈的时长（毫秒）：infiniteRepeatable 的 tween 要 Int，取 864ms 的整数倍（1000 圈），
     * 回卷点与脉冲周期对齐（相位不跳），同时 Float 精度仍足够（ULP < 0.1ms）。
     */
    const val CLOCK_MS: Int = 864_000

    /** 3 格 + 2 隙的总边长（dp）：3×6 + 2×2 = 22dp，与 View 版 onMeasure 一致。 */
    const val BOX_DP: Float = 22f

    /** 单格边长与格间距（dp）。 */
    const val CELL_DP: Float = 6f
    const val GAP_DP: Float = 2f

    /** 单格错相时长与整圈时长（毫秒）。 */
    const val D_MS: Float = 108f
    const val CYCLE_MS: Float = 864f

    /** 静止帧透明度（非峰值档）。 */
    const val IDLE: Float = 0.15f
}

/**
 * Lattice 点阵脉冲指示器：3x3 网格按 orbit 图案（外圈顺时针、中心为洞）级联点亮。
 *
 * 动画参数复刻 react-bits 的 LatticeLoader：关键帧 0/100% 为 IDLE、18/42% 为峰值、
 * 62% 回到 IDLE，缓动 cubic-bezier(0.77, 0, 0.175, 1)。
 * [animating] 为 false 时停在静止帧（不跑时钟）。尺寸由外部 modifier 决定，默认 22dp。
 */
@Composable
@Suppress("FunctionName")
fun LatticeLoader(
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
    animating: Boolean = true,
) {
    val timeMs: Long
    if (animating) {
        val transition = rememberInfiniteTransition(label = "lattice")
        val tick by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = LatticeTiming.CLOCK_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "lattice-clock",
        )
        timeMs = (tick * LatticeTiming.CLOCK_MS).toLong()
    } else {
        timeMs = 0L
    }
    Canvas(modifier.defaultSize(LatticeTiming.BOX_DP.dp)) {
        val side = minOf(size.width, size.height)
        if (side <= 0f) return@Canvas
        // 按 22dp 的盒子等比缩放：View 版 3 格 + 2 隙 = 22dp，这里让格子铺满可用空间。
        val design = LatticeTiming.BOX_DP.dp.toPx()
        val scale = side / design
        val cell = LatticeTiming.CELL_DP.dp.toPx() * scale
        val gap = LatticeTiming.GAP_DP.dp.toPx() * scale
        val radius = (cell * 0.25f).coerceAtLeast(1f)
        var idx = 0
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                val unit = LatticeTiming.cells[idx]
                idx++
                val alpha = if (unit < 0) LatticeTiming.IDLE * 0.47f else latticeCellAlpha(timeMs, unit)
                if (alpha <= 0.004f) continue
                drawRoundRect(
                    color = color,
                    topLeft = Offset(col * (cell + gap), row * (cell + gap)),
                    size = Size(cell, cell),
                    cornerRadius = CornerRadius(radius, radius),
                    alpha = alpha.coerceIn(0f, 1f),
                )
            }
        }
    }
}

/**
 * 单格在时刻 t（毫秒）的透明度。
 *
 * 相位全程留在 Long 域：Float 只有 24 位尾数，运行超过 ~4.6h 后 ms 级量化会占掉
 * 864ms 周期的一大截，长时常驻的脉冲会肉眼可见地抖动。回卷后再转 Float。
 */
internal fun latticeCellAlpha(
    t: Long,
    unit: Int,
): Float {
    val ti = t - (unit * LatticeTiming.D_MS).toLong()
    if (ti < 0L) return LatticeTiming.IDLE
    return latticePulse((ti % LatticeTiming.CYCLE_MS.toLong()).toFloat() / LatticeTiming.CYCLE_MS)
}

/** 关键帧 0/100% IDLE、18/42% peak、62% IDLE。 */
internal fun latticePulse(p: Float): Float =
    when {
        p < 0.18f -> LatticeTiming.IDLE + (1f - LatticeTiming.IDLE) * latticeEase(p / 0.18f)
        p < 0.42f -> 1f
        p < 0.62f -> 1f - (1f - LatticeTiming.IDLE) * latticeEase((p - 0.42f) / 0.2f)
        else -> LatticeTiming.IDLE
    }

/** cubic-bezier(0.77, 0, 0.175, 1)：给定进度 x 返回对应插值（二分求解，与 View 版同算法）。 */
internal fun latticeEase(x: Float): Float {
    var lo = 0f
    var hi = 1f
    var t = x
    repeat(16) {
        t = (lo + hi) / 2f
        if (latticeBezX(t) < x) lo = t else hi = t
    }
    return latticeBezY(t)
}

private fun latticeBezX(t: Float): Float {
    val u = 1f - t
    return 3f * u * u * t * 0.77f + 3f * u * t * t * 0.175f + t * t * t
}

private fun latticeBezY(t: Float): Float {
    val u = 1f - t
    return 3f * u * t * t + t * t * t
}

/** 没有外部尺寸约束时给组件一个默认尺寸（与旧 View 的 wrap_content 测量结果一致）。 */
internal fun Modifier.defaultSize(size: androidx.compose.ui.unit.Dp): Modifier =
    this.then(Modifier.widthIn(min = size)).then(Modifier.heightIn(min = size))

// ---------------------------------------------------------------------------------------------
// StatusMark：任务状态标记
// ---------------------------------------------------------------------------------------------

/**
 * StatusMark 的常量与状态值集合（保持与旧 StatusMarkView 一致）。
 */
object StatusMark {
    /** 全部合法状态：pending / running / done / failed / cancelled。 */
    val KNOWN: Set<String> = setOf("pending", "running", "done", "failed", "cancelled")

    /** 状态集合（与旧 `StatusMarkView.STATUS_VALUES` 同值，便于调用方沿用）。 */
    val STATUS_VALUES: Set<String> get() = KNOWN

    /** 外形尺寸 dp：15 + 2×1.7 ≈ 18.4dp（View 版 onMeasure 同口径）。 */
    const val SIDE_DP: Float = 18.4f

    const val BOX: Float = 24f
    const val STROKE: Float = 2f
    const val RADIUS: Float = 9f
    const val IDLE_DASH: Float = 0.3f
    const val ARC: Float = 0.68f
    const val MUTED: Float = 0.55f
    const val TRACK_STROKE: Float = 0.2f
    const val TRACK_FILL: Float = 0.06f

    /** 环周长（以 24 单位盒计）与 8 段虚线的每段周期。 */
    val RING_UNITS: Float = (2.0 * Math.PI * RADIUS).toFloat()
    val PERIOD_UNITS: Float = RING_UNITS / 8f

    /** 虚线环 <-> 弧 / 实环的融合曲线（cubic-bezier(0.77,0,0.175,1)）。 */
    val morphEase: CubicBezierEasing = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)

    /** 勾 / 叉描画曲线（cubic-bezier(0.23,1,0.32,1)）。 */
    val drawEase: CubicBezierEasing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
}

/**
 * 任务状态标记：行为对齐 React Bits「Status Mark」组件
 * （https://reactbits.dev/c/micro/status-mark ，源码 github.com/DavidHDev/react-bits）。
 *
 * 图形：pending 虚线环 / running 旋转弧 / done 环 + 勾 + 淡底 / failed 环 + 红叉 + 淡底 /
 * cancelled 虚线环 + 灰叉。
 *
 * 状态切换动画（对齐原版）：虚线环与弧之间 300ms 融合（cubic-bezier(0.77,0,0.175,1)）；
 * 弧长 300ms 过渡；旋转弧 1100ms 一圈；勾 / 叉延迟 120ms 后 240ms 描画（ease-out）；
 * 图形颜色 200ms 渐变；底轨与淡底 180~200ms 淡入淡出；离开时勾 / 叉 160ms 擦除。
 *
 * 与 View 版的差异：首次组合直接落到目标态（对应旧版 setStatus(value, false) 的用法），
 * 之后的 status / 颜色变化才走过渡。
 */
@Composable
@Suppress("FunctionName")
fun StatusMark(
    status: String,
    modifier: Modifier = Modifier,
    inkColor: Color? = null,
) {
    // 常量颜色沿用旧 View 默认值：done 绿 / failed 红；主色缺省取当前内容色。
    val doneColor = Color(0xFF22C55E)
    val errorColor = Color(0xFFEF4444)
    val ink = inkColor ?: LocalContentColor.current

    if (status !in StatusMark.KNOWN) {
        // 未知值（如误写 "canceled"）原本会静默落入虚线环分支，这里显式提示便于排查
        Log.w("StatusMark", "未知状态 \"$status\"，将按虚线环（pending）绘制")
    }
    val solid = status == "running" || status == "done" || status == "failed"
    val targetArc = if (status == "running") StatusMark.ARC else 1f
    val targetColor =
        when (status) {
            "done" -> doneColor
            "failed" -> errorColor
            else -> ink
        }
    val targetRing = if (solid) 1f else StatusMark.MUTED
    val targetTrackStroke = if (status == "running") StatusMark.TRACK_STROKE else 0f
    val targetTrackFill = if (status == "done" || status == "failed") StatusMark.TRACK_FILL else 0f
    val showCheck = status == "done"
    val showCross = status == "failed" || status == "cancelled"

    // 首次组合落在目标态；之后的变化才走过渡。
    val primed = remember { booleanArrayOf(false) }
    val animateNow = primed[0]
    primed[0] = true

    val mode = rememberMotionFloat(if (solid) 1f else 0f, 300, StatusMark.morphEase, 0, animateNow)
    val arc = rememberMotionFloat(targetArc, 300, FastOutSlowInEasing, 0, animateNow)
    val ringAlpha = rememberMotionFloat(targetRing, 200, FastOutSlowInEasing, 0, animateNow)
    val trackStroke = rememberMotionFloat(targetTrackStroke, 200, FastOutSlowInEasing, 0, animateNow)
    val trackFill = rememberMotionFloat(targetTrackFill, 180, FastOutSlowInEasing, 0, animateNow)
    val glyphColor = rememberMotionColor(targetColor, 200, FastOutSlowInEasing, animateNow)
    val checkP =
        rememberMotionFloat(
            if (showCheck) 1f else 0f,
            motionMs = if (showCheck) 240 else 160,
            easing = if (showCheck) StatusMark.drawEase else FastOutSlowInEasing,
            delayMs = if (showCheck) 120 else 0,
            animate = animateNow,
        )
    val crossP =
        rememberMotionFloat(
            if (showCross) 1f else 0f,
            motionMs = if (showCross) 240 else 160,
            easing = if (showCross) StatusMark.drawEase else FastOutSlowInEasing,
            delayMs = if (showCross) 120 else 0,
            animate = animateNow,
        )

    // 旋转弧：running 时 1100ms 一圈（View 版用 travelPx 相位，按 1100ms 绕环一周）。
    val spin: Float
    if (status == "running") {
        val transition = rememberInfiniteTransition(label = "status-mark-spin")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 1100, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "status-mark-angle",
        )
        spin = angle
    } else {
        spin = 0f
    }

    Canvas(
        modifier
            .defaultSize(StatusMark.SIDE_DP.dp)
            .semantics { stateDescription = status },
    ) {
        val side = minOf(size.width, size.height)
        if (side <= 0f) return@Canvas
        // 以 24 单位盒为坐标系缩放（View 版 BOX=24，外宽 = 15 + 2×1.7 ≈ 18.4dp）：
        // 1 单位 = side / 24 px，环外径 = (9 + 1) × 2 单位 ≈ 15.3dp，落在 18.4dp 占位盒内。
        val u = side / StatusMark.BOX
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = StatusMark.RADIUS * u
        val c = StatusMark.RING_UNITS * u
        val p = StatusMark.PERIOD_UNITS * u
        val strokeWidth = StatusMark.STROKE * u
        if (r <= 0f) return@Canvas

        // 1) 底轨：完成态淡底（填充）/ running 浅色底环（描边）
        if (trackFill > 0.001f) {
            drawCircle(
                color = glyphColor.copy(alpha = glyphColor.alpha * trackFill.coerceIn(0f, 1f)),
                radius = r,
                center = Offset(cx, cy),
            )
        }
        if (trackStroke > 0.001f) {
            drawCircle(
                color = glyphColor.copy(alpha = glyphColor.alpha * trackStroke.coerceIn(0f, 1f)),
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        // 2) 主环：8 段虚线 <-> 弧 / 实环（dash 与 gap 随 mode / arc 融合）
        val dash = StatusMark.IDLE_DASH * p + (arc * c - StatusMark.IDLE_DASH * p) * mode
        val gap = (1f - StatusMark.IDLE_DASH) * p + ((1f - arc) * c - (1f - StatusMark.IDLE_DASH) * p) * mode
        val ringColor = glyphColor.copy(alpha = glyphColor.alpha * ringAlpha.coerceIn(0f, 1f))
        val ringEffect =
            if (gap <= 0.05f) {
                null
            } else {
                PathEffect.dashPathEffect(floatArrayOf(dash.coerceAtLeast(0.01f), gap), 0f)
            }
        val ringStyle = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = ringEffect)
        // View 版从正上方（-90°）顺时针画整圈；Compose 的 drawArc 0° 在正右方，所以整体转 -90°。
        rotate(-90f, pivot = Offset(cx, cy)) {
            // 旋转相位用 startAngle 偏移（等价于 View 版 DashPathEffect 的 phase 绕环移动）。
            drawArc(
                color = ringColor,
                startAngle = spin,
                sweepAngle = 359.99f,
                useCenter = false,
                topLeft = Offset(cx - r, cy - r),
                size = Size(r * 2f, r * 2f),
                style = ringStyle,
            )
        }

        // 3) 勾 / 叉（按绘制进度描画）
        if (checkP > 0.001f) {
            val check =
                Path().apply {
                    moveTo(cx - 4.5f * u, cy + 0.25f * u)
                    lineTo(cx - 1.5f * u, cy + 3.25f * u)
                    lineTo(cx + 4.75f * u, cy - 3.25f * u)
                }
            drawSegment(listOf(check), checkP, glyphColor, strokeWidth)
        }
        if (crossP > 0.001f) {
            // 叉由两条独立对角线组成：Compose 的 PathMeasure 没有 nextContour，拆成两个 Path 累加长度。
            val a =
                Path().apply {
                    moveTo(cx - 3.5f * u, cy - 3.5f * u)
                    lineTo(cx + 3.5f * u, cy + 3.5f * u)
                }
            val b =
                Path().apply {
                    moveTo(cx + 3.5f * u, cy - 3.5f * u)
                    lineTo(cx - 3.5f * u, cy + 3.5f * u)
                }
            drawSegment(listOf(a, b), crossP, glyphColor, strokeWidth)
        }
    }
}

/**
 * 在 DrawScope 里按进度描画一组子路径（0..1；>=0.999 画整条）。
 *
 * Compose 的 PathMeasure 没有 nextContour，所以调用方把「多条 contour 的路径」拆成
 * 多个单 contour 的 Path 传进来，这里按总长度累计进度逐条描画。
 */
private fun DrawScope.drawSegment(
    paths: List<Path>,
    progress: Float,
    color: Color,
    strokeWidth: Float,
) {
    val style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
    if (progress >= 0.999f) {
        for (path in paths) drawPath(path, color, style = style)
        return
    }
    val measures = paths.map { path -> PathMeasure().apply { setPath(path, false) } }
    var remaining = measures.sumOf { it.length.toDouble() }.toFloat() * progress.coerceIn(0f, 1f)
    val out = Path()
    for (measure in measures) {
        if (remaining <= 0f) break
        val seg = minOf(remaining, measure.length)
        if (seg > 0f) measure.getSegment(0f, seg, out, true)
        remaining -= measure.length
    }
    drawPath(out, color, style = style)
}

/** 跟随目标浮点的过渡值：`animate` 为 false 时直接跳变（首次组合）。 */
@Composable
private fun rememberMotionFloat(
    target: Float,
    motionMs: Int,
    easing: Easing,
    delayMs: Int,
    animate: Boolean,
): Float {
    val value by animateFloatAsState(
        targetValue = target,
        animationSpec =
            if (animate) {
                tween(durationMillis = motionMs, delayMillis = delayMs, easing = easing)
            } else {
                snap()
            },
        label = "motion-float",
    )
    return value
}

/** 跟随目标颜色的过渡值：`animate` 为 false 时直接跳变（首次组合）。 */
@Composable
private fun rememberMotionColor(
    target: Color,
    motionMs: Int,
    easing: Easing,
    animate: Boolean,
): Color {
    val state = remember { Animatable(target) }
    LaunchedEffect(target) {
        if (state.value != target) {
            state.animateTo(target, tween(durationMillis = motionMs, easing = easing))
        }
    }
    return if (animate) state.value else target
}

// ---------------------------------------------------------------------------------------------
// SendMode：长按发送按钮浮出的模式选择条
// ---------------------------------------------------------------------------------------------

/**
 * 三种发送模式的名称（从上到下依次是 Yolo、Build、Chat）。
 *
 * 保留在 object 里是为了调用方仍按 `SendModeView.MODES` 取名字
 * （长按松手后 `SendModeView.MODES[sendModeIndex]` 送消息）。
 */
object SendModeView {
    /** 三种发送模式的名称（从上到下依次是 Yolo、Build、Chat）。 */
    val MODES: Array<String> = arrayOf("Yolo", "Build", "Chat")

    /** 行距（点与点之间、以及最下方点到发送按钮中心的距离）= 58dp，与旧 View 的 rowStep 一致。 */
    const val ROW_STEP_DP: Float = 58f

    /** 模式条的外宽：点列 64dp + 标签区 160dp。 */
    const val WIDTH_DP: Float = 224f

    /** 模式条的外高：3 行 × 58dp + 上下各 16dp。 */
    const val HEIGHT_DP: Float = 206f

    /** 最下方那个点的中心相对条目顶部的 Y（dp）：16 + 58 × 2.5 = 161。 */
    const val BOTTOM_DOT_CENTER_DP: Float = 161f
}

/**
 * 拖动映射：手指上移（deltaY 为负）选更靠前的项（下标变小），下移选更靠后的项
 * （与参考一致，[SendModeView.MODES] 从上到下 0..2）。行程按行距四舍五入到最近一档。
 */
fun sendModeSelectionForDrag(
    baseIndex: Int,
    deltaY: Float,
    rowStepPx: Float,
): Int {
    if (rowStepPx <= 0f) return baseIndex.coerceIn(0, SendModeView.MODES.lastIndex)
    val steps = (deltaY / rowStepPx).roundToInt()
    return (baseIndex + steps).coerceIn(0, SendModeView.MODES.lastIndex)
}

/** 手指回到按下点附近（半个行距内）＝取消态：此时不切档，松手也不发送。 */
fun sendModeIsCancelling(
    deltaY: Float,
    rowStepPx: Float,
): Boolean {
    if (rowStepPx <= 0f) return true
    return abs(deltaY) < rowStepPx / 2f
}

/**
 * 模式条的状态：选中项、取消态、可见性。
 *
 * 手势接线由页面负责（长按发送按钮 → [beginDrag]；移动 → [updateDrag]；
 * 松手前读 [isCancelling] 决定发送还是取消；收起 → [hide]）。
 */
class SendModeState {
    /** 当前选中项，默认选中 Build（1），与旧 View 一致。 */
    var selectedIndex: Int by mutableIntStateOf(1)

    /** 当前是否处于「松手即取消」的位置。 */
    var isCancelling: Boolean by mutableStateOf(false)

    /** 模式条是否可见（[show] / [hide] 控制）。 */
    var visible: Boolean by mutableStateOf(false)
        private set

    private var dragBaseIndex: Int = 1

    /** 设定当前选中项（默认是 Build）；越界会被夹到合法档位。 */
    fun setSelected(index: Int) {
        val target = index.coerceIn(0, SendModeView.MODES.lastIndex)
        if (target == selectedIndex) return
        selectedIndex = target
    }

    /** 记录长按起点，用于把手指位移换算成选项。新一轮手势从「未取消」开始。 */
    fun beginDrag() {
        dragBaseIndex = selectedIndex.coerceIn(0, SendModeView.MODES.lastIndex)
        if (isCancelling) isCancelling = false
    }

    /**
     * 手指移动（deltaY = 当前位置 - 按下位置）：向上移（deltaY 为负）即选上一项；
     * 回到按下点附近进入取消态并回到基准项；拖动时高亮点立即跟手。
     */
    fun updateDrag(
        deltaY: Float,
        rowStepPx: Float,
    ) {
        val cancel = sendModeIsCancelling(deltaY, rowStepPx)
        if (cancel != isCancelling) isCancelling = cancel
        if (cancel) {
            // 取消态回到基准项，避免高亮停在上一档，与松手时的行为保持一致
            selectedIndex = dragBaseIndex
            return
        }
        selectedIndex = sendModeSelectionForDrag(dragBaseIndex, deltaY, rowStepPx)
    }

    /** 手势结束/松手：清掉取消态（松手前由调用方读取 [isCancelling] 判定是否发送）。 */
    fun endDrag() {
        if (isCancelling) isCancelling = false
    }

    /** 露出模式条：每次浮出都从「未取消」开始，避免上一轮的红色底残留。 */
    fun show() {
        isCancelling = false
        visible = true
    }

    /** 收起模式条，并清掉取消态。 */
    fun hide() {
        isCancelling = false
        visible = false
    }
}

/**
 * 发送模式条：竖向「标签 + 圆点」三行，选中行的圆点变成向上的箭头、标签点亮。
 * 全部跟随应用主题：点用主色，文字用 onSurface，箭头用 onPrimary。
 * 不画任何底色：参考交互里没有胶囊，只有文字与点。
 */
@Composable
@Suppress("FunctionName")
fun SendModeStrip(
    state: SendModeState,
    modifier: Modifier = Modifier,
) {
    val appear by animateFloatAsState(
        targetValue = if (state.visible) 1f else 0f,
        animationSpec =
            tween(
                durationMillis = if (state.visible) Motion.STANDARD.toInt() else Motion.QUICK.toInt(),
                easing = MotionM3,
            ),
        label = "send-mode-appear",
    )
    if (appear <= 0.001f) return
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary
    val textColor = MaterialTheme.colorScheme.onSurface
    val dimTextColor = textColor.copy(alpha = 0.52f)
    // 高亮位置随选中项平滑移动（拖动时 selectedIndex 直接变，下方状态动画紧跟，不被回写）。
    val animatedIndex by animateFloatAsState(
        targetValue = state.selectedIndex.toFloat(),
        animationSpec = tween(durationMillis = Motion.STANDARD.toInt(), easing = MotionM3),
        label = "send-mode-index",
    )
    // 各点依次浮现：出现进度过 25% 后逐行显出；淡入时整体上移 12dp。
    val reveal = ((appear - 0.25f) / 0.75f).coerceIn(0f, 1f)

    Column(
        modifier
            .width(SendModeView.WIDTH_DP.dp)
            .height(SendModeView.HEIGHT_DP.dp)
            .padding(top = ((1f - appear) * 12f).dp)
            .alpha(appear),
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.End,
    ) {
        SendModeView.MODES.forEachIndexed { index, label ->
            val near = (1f - abs(index - animatedIndex)).coerceIn(0f, 1f)
            val rowReveal = (reveal * SendModeView.MODES.size - index).coerceIn(0f, 1f)
            Row(
                Modifier
                    .height(SendModeView.ROW_STEP_DP.dp)
                    .alpha(rowReveal),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    color = lerp(dimTextColor, textColor, near),
                    fontSize = 15.sp,
                    fontWeight = if (near > 0.5f) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier =
                        Modifier
                            .width(150.dp)
                            .padding(end = 10.dp),
                )
                Box(
                    Modifier
                        .width(64.dp)
                        .height(SendModeView.ROW_STEP_DP.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SendModeDot(near = near, accent = accent, onAccent = onAccent, textColor = textColor)
                }
            }
        }
    }
}

/** 单行的圆点/高亮大点/箭头（与 View 版 onDraw 的 near 插值同口径）。 */
@Composable
@Suppress("FunctionName")
private fun SendModeDot(
    near: Float,
    accent: Color,
    onAccent: Color,
    textColor: Color,
) {
    Canvas(Modifier.size(32.dp)) {
        val c = center
        if (near > 0.02f) {
            // 高亮点：位置与大小随动画过渡，用主题主色
            val small = 5.5.dp.toPx()
            val radius = small + (13.dp.toPx() - small) * near
            drawCircle(accent.copy(alpha = near), radius = radius, center = c)
            if (near > 0.6f) {
                val arrowAlpha = ((near - 0.6f) / 0.4f).coerceIn(0f, 1f)
                val d = 5.dp.toPx()
                val w = 4.dp.toPx()
                val arm = 1.dp.toPx()
                val arrow =
                    Path().apply {
                        moveTo(c.x, c.y + d)
                        lineTo(c.x, c.y - d)
                        moveTo(c.x - w, c.y - arm)
                        lineTo(c.x, c.y - d)
                        lineTo(c.x + w, c.y - arm)
                    }
                drawPath(
                    arrow,
                    onAccent.copy(alpha = arrowAlpha),
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        } else {
            // 常规点用中性色：浅色模式黑、深色模式白（onSurface）
            drawCircle(textColor.copy(alpha = 170f / 255f), radius = 5.5.dp.toPx(), center = c)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// StrengthSlider：模型强度五档滑杆
// ---------------------------------------------------------------------------------------------

/**
 * 模型强度滑杆的档位与几何常量。
 *
 * 5 档：轻度 / 中 / 高 / 极高 / Max。轨道左端到滑块为渐变填充（深主色 -> 主色），
 * 中间 5 个刻度点，滑块是主色圆；到 Max 档时轨道上铺一层缓慢闪烁的星点、滑块周围扩散粒子。
 */
object StrengthSliderView {
    /** 五档：轻度 / 中 / 高 / 极高 / Max。 */
    val LEVELS: List<String> = listOf("轻度", "中", "高", "极高", "Max")

    /** 轨道高度（dp）。 */
    const val TRACK_HEIGHT_DP: Float = 30f

    /** 滑块半径（dp）：控件总高 = 2 × 半径。 */
    const val KNOB_RADIUS_DP: Float = 18f

    /** 星点呼吸循环时长：常驻动画，不属于 Motion 的一次性过渡三档。 */
    const val STAR_LOOP_MS: Int = 2200
}

/** 把滑杆 x（左右各留一个滑块半径）映射成 0..1 的比例，再吸附到最近档位。 */
internal fun strengthLevelAtX(
    x: Float,
    left: Float,
    right: Float,
): Int {
    if (right <= left) return 0
    val raw = ((x - left) / (right - left)).coerceIn(0f, 1f)
    return (raw * StrengthSliderView.LEVELS.lastIndex).roundToInt().coerceIn(0, StrengthSliderView.LEVELS.lastIndex)
}

/**
 * 五档强度滑杆。
 *
 * 手势：横向位移过 touchSlop 且压过纵向才改值（从滑杆起步的纵向滚动不受影响）；
 * 没锁定手势的抬起算点击（tap-to-seek）；取消手势回滚到按下时的档位
 * （OCR #820：不能把未确认值持久化）。对外只在档位真正变化时回调 [onLevelChanged]。
 */
@Composable
@Suppress("FunctionName")
fun StrengthSlider(
    level: Int,
    onLevelChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeLevel = level.coerceIn(0, StrengthSliderView.LEVELS.lastIndex)
    val scheme = MaterialTheme.colorScheme
    val primary = scheme.primary
    val trackColor = scheme.surfaceContainerHighest
    // 渐变起点：主色与轨道色按 0.45 混（与 View 版 fillStart 同口径）。
    val fillStart = Color(blendArgb(primary.toArgb(), trackColor.toArgb(), 0.45f))
    val knobRadius = StrengthSliderView.KNOB_RADIUS_DP
    val density = LocalDensity.current
    val maxLevel = StrengthSliderView.LEVELS.lastIndex

    // 拖动中的比例（跟手）；松手后交给动画吸附到档位。
    var draggingFraction by remember { mutableStateOf<Float?>(null) }
    // 外部 level 变化（重置、无障碍调档）时也清掉拖动中的残余比例，让动画接回。
    var lastSafeLevel by remember { mutableStateOf(safeLevel) }
    if (lastSafeLevel != safeLevel) {
        lastSafeLevel = safeLevel
        draggingFraction = null
    }
    val settledFraction by animateFloatAsState(
        targetValue = safeLevel.toFloat() / maxLevel,
        animationSpec = tween(durationMillis = Motion.EMPHASIZED.toInt(), easing = MotionM3),
        label = "strength-knob",
    )
    val fraction = draggingFraction ?: settledFraction
    val isMax = safeLevel == maxLevel

    // 星点：只在 Max 档显示，淡入淡出；常驻闪烁循环只在可见时跑。
    val starsAlpha by animateFloatAsState(
        targetValue = if (isMax) 1f else 0f,
        animationSpec = tween(durationMillis = Motion.EMPHASIZED.toInt(), easing = MotionM3),
        label = "strength-stars",
    )
    val starClock: Float
    if (starsAlpha > 0.01f) {
        val transition = rememberInfiniteTransition(label = "strength-stars")
        val tick by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = StrengthSliderView.STAR_LOOP_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "strength-stars-clock",
        )
        // 与 View 版一致：每 60fps 帧推进 0.055，一个 2200ms 循环合计约 7.26（132 帧）。
        starClock = tick * 7.26f
    } else {
        starClock = 0f
    }

    // 粒子：Max 档常驻爆发（位置按真实时间推进，寿终即清）。
    val particles = remember { mutableStateListOf<SliderParticle>() }
    var particleLastMs by remember { mutableStateOf(-1L) }
    var spawnSeed by remember { mutableFloatStateOf(0f) }
    val motionTick: Float
    if (isMax) {
        val transition = rememberInfiniteTransition(label = "strength-particles")
        val tick by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = PARTICLE_TICK_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "strength-particles-tick",
        )
        motionTick = tick
    } else {
        motionTick = 0f
    }
    // 布局缓存：触摸回调与粒子推进都要用到当前宽度（px）。drawWithCache 在布局阶段写。
    val metrics = remember { floatArrayOf(0f, 0f) }
    LaunchedEffect(isMax) {
        if (!isMax) {
            particles.clear()
        } else if (particles.isEmpty()) {
            spawnSliderParticles(particles, fraction, density.density, spawnSeed.toInt())
            spawnSeed += 1f
            particleLastMs = -1L
        }
    }
    LaunchedEffect(motionTick) {
        if (!isMax) return@LaunchedEffect
        val now = System.nanoTime() / 1_000_000L
        val prev = particleLastMs
        particleLastMs = now
        // 首帧没有上一帧时间，dt 记 0，避免一次跳变；上限 100ms 防止卡顿后瞬移。
        val dt = if (prev < 0L) 0f else ((now - prev) / 1000f).coerceIn(0f, 0.1f)
        advanceSliderParticles(particles, dt, (metrics[1] - metrics[0] * 2f).coerceAtLeast(1f))
        if (particles.isEmpty()) {
            spawnSliderParticles(particles, fraction, density.density, spawnSeed.toInt())
            spawnSeed += 1f
        }
    }
    val latestLevel by rememberUpdatedState(safeLevel)
    val latestOnChange by rememberUpdatedState(onLevelChanged)
    val latestFraction by rememberUpdatedState(fraction)

    Canvas(
        modifier
            .height((knobRadius * 2f).dp)
            .fillMaxWidth()
            .clipToBounds()
            .drawWithCache {
                metrics[0] = knobRadius * this.density
                metrics[1] = size.width
                onDrawBehind {}
            }.strengthSliderGestures(
                metrics = metrics,
                currentLevel = latestLevel,
                onLevel = latestOnChange,
                onFraction = { draggingFraction = it },
                onRelease = { draggingFraction = null },
            ).semantics {
                val label = StrengthSliderView.LEVELS[safeLevel]
                contentDescription = "模型强度，$label"
                stateDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(safeLevel.toFloat(), 0f..maxLevel.toFloat())
                setProgress { value ->
                    val target = value.roundToInt().coerceIn(0, maxLevel)
                    if (target != safeLevel) latestOnChange(target)
                    true
                }
            },
    ) {
        if (size.width <= 0f) return@Canvas
        val knobPx = knobRadius.dp.toPx()
        val centerY = size.height / 2f
        val left = knobPx
        val right = size.width - knobPx
        val radius = StrengthSliderView.TRACK_HEIGHT_DP.dp.toPx() / 2f
        val trackW = right - left
        val knobX = left + trackW * latestFraction

        // 轨道
        drawRoundRect(
            color = trackColor,
            topLeft = Offset(left, centerY - radius),
            size = Size(trackW, radius * 2f),
            cornerRadius = CornerRadius(radius, radius),
        )
        // 轨道左端到滑块的渐变填充（深主色 -> 主色）
        if (knobX > left + 1f) {
            drawRoundRect(
                brush =
                    Brush.horizontalGradient(
                        colors = listOf(fillStart, primary),
                        startX = left,
                        endX = right,
                    ),
                topLeft = Offset(left, centerY - radius),
                size = Size(knobX - left, radius * 2f),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
        // 刻度点：滑块左侧的用白色半透明，右侧的用黑色半透明（与 View 版一致）
        val dotInset = 12.dp.toPx()
        val dotStart = left + dotInset
        val dotSpan = trackW - dotInset * 2
        for (i in 0..maxLevel) {
            val x = dotStart + dotSpan * i / maxLevel
            val color = if (x <= knobX) Color.White.copy(alpha = 0x66 / 255f) else Color.Black.copy(alpha = 0x33 / 255f)
            drawCircle(color = color, radius = 2.6f.dp.toPx(), center = Offset(x, centerY))
        }
        // 星点：只有 Max 档才出现，颜色跟随主题（主色的浅调）
        if (starsAlpha > 0.01f) {
            drawStrengthStars(
                clock = starClock,
                starsAlpha = starsAlpha,
                color = primary,
                left = left,
                right = right,
                centerY = centerY,
                trackHeight = StrengthSliderView.TRACK_HEIGHT_DP.dp.toPx(),
                dpScale = density.density,
            )
        }
        // 滑块（底下带一点投影）
        drawCircle(color = Color(0x1A000000), radius = knobPx, center = Offset(knobX, centerY + 2.dp.toPx()))
        drawCircle(color = primary, radius = knobPx, center = Offset(knobX, centerY))
        // 粒子
        for (p in particles) {
            val alpha = (p.life * 150f).toInt().coerceIn(0, 255) / 255f
            val color = if (p.life > 0.72f) Color.White.copy(alpha = alpha) else primary.copy(alpha = alpha)
            val px = left + trackW * p.x
            val py = centerY + p.y
            if (p.square) {
                drawRect(color, topLeft = Offset(px - p.radius, py - p.radius), size = Size(p.radius * 2f, p.radius * 2f))
            } else {
                drawCircle(color, radius = p.radius, center = Offset(px, py))
            }
        }
    }
}

/**
 * 强度滑杆的手势：横向拖动改值、点按定位、取消回滚（[metrics] = [滑块半径 px, 控件宽 px]）。
 *
 * 回调与当前档位经 rememberUpdatedState 读取：pointerInput(Unit) 的协程只在首次组合启动，
 * 直接捕获值参数会一直用第一次组合时的旧闭包/旧档位。
 */
@Composable
private fun Modifier.strengthSliderGestures(
    metrics: FloatArray,
    currentLevel: Int,
    onLevel: (Int) -> Unit,
    onFraction: (Float?) -> Unit,
    onRelease: () -> Unit,
): Modifier {
    val levelState = rememberUpdatedState(currentLevel)
    val onLevelState = rememberUpdatedState(onLevel)
    val onFractionState = rememberUpdatedState(onFraction)
    val onReleaseState = rememberUpdatedState(onRelease)
    return pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var locked = false
            // 整段手势是否动过 slop：Main 阶段子节点先于父容器收到事件，父容器（滚动列表）
            // 的消费在本节点这一轮之后才发生，读不到；改成按位移判定——纵向滚动必然超过
            // slop，抬手时就不该再当作点按定位去改档位（OCR medium）。
            var moved = false
            var lastLevel = levelState.value
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    // 抬起：它是唯一指针时才算（多指不参与该手势）。
                    if (event.changes.none { it.pressed && it.id != down.id }) {
                        if (!locked && !moved) {
                            applyStrengthDrag(change.position.x, metrics, lastLevel, onFractionState.value) { l ->
                                lastLevel = l
                                onLevelState.value(l)
                            }
                        }
                        // 松手：把跟手比例交回给动画（滑块弹到目标刻度，与 View 版 setLevel 相同）。
                        onReleaseState.value()
                    }
                    break
                }
                val dx = abs(change.position.x - down.position.x)
                val dy = abs(change.position.y - down.position.y)
                if (dx > slop || dy > slop) moved = true
                // 横向过 slop 且压过纵向才锁定手势（从滑杆起步的纵向滚动照常交给父容器）。
                if (!locked && dx > slop && dx > dy) locked = true
                if (locked) {
                    applyStrengthDrag(change.position.x, metrics, lastLevel, onFractionState.value) { l ->
                        lastLevel = l
                        onLevelState.value(l)
                    }
                    // 只在锁定手势后消费事件：未过 slop 的纵向拖动要留给父容器滚动。
                    change.consume()
                }
            }
        }
    }
}

/**
 * 拖动中：比例跟手，档位吸附后才回调（未变化不回调）。
 * 沿用 View 版口径：fraction 始终跟随手指，对外报告的 level 吸附到刻度。
 */
private fun applyStrengthDrag(
    x: Float,
    metrics: FloatArray,
    currentLevel: Int,
    onFraction: (Float?) -> Unit,
    onLevel: (Int) -> Unit,
) {
    val left = metrics[0]
    val right = metrics[1] - metrics[0]
    if (right <= left) return
    val raw = ((x - left) / (right - left)).coerceIn(0f, 1f)
    onFraction(raw)
    val snapped = (raw * StrengthSliderView.LEVELS.lastIndex).roundToInt().coerceIn(0, StrengthSliderView.LEVELS.lastIndex)
    if (snapped != currentLevel) onLevel(snapped)
}

/** 粒子：x 是轨道比例，y 是相对轨道中心的 px 偏移，dx/dy 单位 px/s。 */
private class SliderParticle(
    var x: Float,
    var y: Float,
    val dx: Float,
    val dy: Float,
    var life: Float,
    val radius: Float,
    val square: Boolean,
)

/** 粒子推进节拍（毫秒）：位移按真实经过时间推进，高刷屏上不会比 60Hz 跑得更快。 */
private const val PARTICLE_TICK_MS: Int = 48

/** 等色板计算结果的上限（毫秒）：计算失败时 PaletteState.request 不回调，靠它兜底避免挂起。 */
private const val PALETTE_REQUEST_TIMEOUT_MS: Long = 10_000L

/** Max 档的粒子：16 颗随机方向扩散，寿命约 1/1.1 秒（与 View 版同口径）。 */
private fun spawnSliderParticles(
    out: MutableList<SliderParticle>,
    fraction: Float,
    density: Float,
    seed: Int,
) {
    out.clear()
    val random = Random(seed * 31 + 7)
    repeat(16) {
        val angle = random.nextFloat() * 6.2832f
        val speed = (18f + random.nextFloat() * 26f) * density
        out +=
            SliderParticle(
                x = fraction.coerceIn(0f, 1f),
                y = 0f,
                dx = cos(angle) * speed,
                dy = sin(angle) * speed,
                life = 1f,
                radius = (1.4f + random.nextFloat() * 2.0f) * density,
                square = random.nextFloat() < 0.4f,
            )
    }
}

/** 按真实经过的秒数推进粒子（[trackPixels] 用于把 dx 像素/秒 换算成轨道比例）。 */
private fun advanceSliderParticles(
    list: MutableList<SliderParticle>,
    dtSeconds: Float,
    trackPixels: Float,
) {
    if (dtSeconds <= 0f) return
    val span = trackPixelSafe(trackPixels)
    for (p in list) {
        p.x += p.dx * dtSeconds / span
        p.y += p.dy * dtSeconds
        p.life -= dtSeconds * 1.1f
    }
    list.removeAll { it.life <= 0f }
}

/** 轨道宽度兜底：极端情况下宽度为 0 时避免除零。 */
private fun trackPixelSafe(v: Float): Float = if (v <= 1f) 1f else v

/** 一颗轨道星点的随机种子（0..1，缓存一次，避免每帧重建 38 颗星与 Random）。 */
private class StarSeed(
    val fx: Float,
    val fy: Float,
    val fr: Float,
    val phase: Float,
    val speed: Float,
)

/** 38 颗固定种子随机分布（与旧实现 Random(7) 的取值顺序一致）。 */
private val strengthStarSeeds: List<StarSeed> =
    run {
        val random = Random(7)
        List(38) {
            StarSeed(
                fx = random.nextFloat(),
                fy = random.nextFloat(),
                fr = random.nextFloat(),
                phase = random.nextFloat() * 6.2832f,
                speed = 0.5f + random.nextFloat() * 1.1f,
            )
        }
    }

/** 轨道星点：38 颗固定种子随机分布，缓慢闪烁（正弦驱动）。 */
private fun DrawScope.drawStrengthStars(
    clock: Float,
    starsAlpha: Float,
    color: Color,
    left: Float,
    right: Float,
    centerY: Float,
    trackHeight: Float,
    dpScale: Float,
) {
    for (seed in strengthStarSeeds) {
        val x = left + seed.fx * (right - left)
        val y = centerY + (seed.fy - 0.5f) * trackHeight * 0.72f
        val radius = (0.8f + seed.fr * 1.7f) * dpScale
        val alpha =
            (0.28f + 0.5f * (0.5f + 0.5f * sin(clock * seed.speed + seed.phase)))
                .coerceIn(0f, 1f) * starsAlpha
        drawCircle(color = color.copy(alpha = alpha), radius = radius, center = Offset(x, y))
    }
}

/** 两色按 ratio 混合（与 View 版 blend 同口径：ratio 是 a 的权重）。 */
internal fun blendArgb(
    a: Int,
    b: Int,
    ratio: Float,
): Int {
    val r = (android.graphics.Color.red(a) * ratio + android.graphics.Color.red(b) * (1 - ratio)).toInt()
    val g = (android.graphics.Color.green(a) * ratio + android.graphics.Color.green(b) * (1 - ratio)).toInt()
    val bl = (android.graphics.Color.blue(a) * ratio + android.graphics.Color.blue(b) * (1 - ratio)).toInt()
    return android.graphics.Color.rgb(r, g, bl)
}

// ---------------------------------------------------------------------------------------------
// PaletteSwatch：三段弧色块预览
// ---------------------------------------------------------------------------------------------

/**
 * 三段弧色块预览：外圈是 primary 30% 透明的圆角底，里面用三段弧画出
 * primaryContainer（180°）/ secondaryContainer（90°）/ tertiaryContainer（90°）。
 *
 * 为什么不是纯色圆点：用户选的是**种子色**，真正决定观感的是整套色板；
 * 纯色圆点看不出这套色板长什么样，也看不出不同配色风格的差别。三段弧把
 * 「容器色 + 主色底」直接画出来，切风格时色块本身就会明显变化。
 *
 * [palette] 为 null 时什么都不画（与旧 View 的 palette 未就绪一致）。
 */
@Composable
@Suppress("FunctionName")
fun PaletteSwatch(
    palette: SeedPalette?,
    modifier: Modifier = Modifier,
) {
    if (palette == null) {
        Box(modifier)
        return
    }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val side = minOf(w, h)
        val left = (w - side) / 2f
        val top = (h - side) / 2f
        val radius = side / 2f
        // 外圈：primary 30% 透明度的圆角底（圆角取半径，即圆形）。
        drawRoundRect(
            color = Color(PaletteSwatchGeometry.background(palette)),
            topLeft = Offset(left, top),
            size = Size(side, side),
            cornerRadius = CornerRadius(radius, radius),
        )
        // 三段弧：留出一圈内边距，弧宽取色块边长的 22%。
        val stroke = side * PaletteSwatchGeometry.STROKE_RATIO
        val inset = stroke / 2f + side * PaletteSwatchGeometry.RING_INSET_RATIO
        val arcSize = Size(side - inset * 2f, side - inset * 2f)
        for (arc in PaletteSwatchGeometry.arcs(palette)) {
            drawArc(
                color = Color(arc.color),
                startAngle = arc.start,
                sweepAngle = arc.sweep,
                useCenter = false,
                topLeft = Offset(left + inset, top + inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Butt),
            )
        }
    }
}

/**
 * 按「种子 × 风格 × 明暗」取色板：命中缓存立刻返回，否则在后台线程算，
 * 算好前返回 null（与旧 PaletteSwatchView.setSeed 同口径）。
 *
 * PaletteState.request 未命中缓存时在后台线程异步回调；这里挂起等待回调（跨线程发布安全），
 * 不阻塞主线程。计算失败时 request 不会回调（PaletteState 的既定口径），所以等待带超时兜底，
 * 超时按「算不出来」回落，不能让 LaunchedEffect 永久挂起。
 */
@Composable
fun rememberSeedPalette(
    seed: Int,
    style: PaletteStyle,
): SeedPalette? {
    val context = LocalContext.current
    val dark = isDarkConfiguration(context)
    val key = remember(seed, style, dark) { PaletteState.Key(seed, style, dark) }
    var palette by remember(key) { mutableStateOf(PaletteState.paletteFor(key)) }
    LaunchedEffect(key) {
        val cached = PaletteState.paletteFor(key)
        if (cached != null) {
            palette = cached
            return@LaunchedEffect
        }
        // 不用 CompletableDeferred.await()：计算失败时回调永不触发，会永久挂起并泄漏协程；
        // 超时兜底后按「算不出来」回落（palette 保持 null，继续用兜底色板）。
        val computed =
            withTimeoutOrNull(PALETTE_REQUEST_TIMEOUT_MS) {
                suspendCancellableCoroutine<SeedPalette> { cont ->
                    PaletteState.request(key) { computedPalette ->
                        if (cont.isActive) cont.resume(computedPalette)
                    }
                }
            }
        if (computed != null) palette = computed
    }
    return palette
}

// ---------------------------------------------------------------------------------------------
// UsageHeatmap：活跃度热力图
// ---------------------------------------------------------------------------------------------

/** 热力图布局常量（dp，与 View 版同尺寸；命中判定仍走旧 [hitCell] 的 px 口径）。 */
internal object HeatmapLayout {
    const val CELL_DP: Int = 11
    const val GAP_DP: Int = 3
    const val ROW_GAP_DP: Int = 3
    const val LEFT_PAD_DP: Int = 16
    const val TOP_PAD_DP: Int = 14
    const val BOTTOM_PAD_DP: Int = 14
    const val RADIUS_DP: Float = 2f
    const val LABEL_SP: Float = 9f
    const val TEXT_SP: Float = 11f
}

/** 热力图的配色（一次取好，避免逐格查主题）。 */
internal data class HeatmapColors(
    val level: List<Color>,
    val empty: Color,
    val selected: Color,
    val label: Color,
)

@Composable
private fun rememberHeatmapColors(): HeatmapColors {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        val rgb = scheme.primary.toArgb()
        val alphas = listOf(0x1A, 0x4D, 0x80, 0xB3, 0xFF)
        HeatmapColors(
            level = alphas.map { a -> Color((rgb and 0x00FFFFFF) or (a shl 24)) },
            empty = scheme.onSurfaceVariant.copy(alpha = 0x1A / 255f),
            selected = scheme.onSurface,
            label = scheme.onSurfaceVariant,
        )
    }
}

/**
 * 活跃度热力图。
 *
 * 内核的 `usage/stats` 已经把数据算好了：`heatmap.weeks[].days[]`，每格带 `level`（0..4）、
 * `totalTokens`、`turnCount`、`toolCallCount`，且首尾可能为 null（补齐整周的空格）。
 * 所以这里不做统计，只负责把格子画出来，并在缺字段时自己兜一层。
 *
 * 布局是日历式：一列一周，一行一周里的一天。列数由数据决定，行固定 7 行，
 * 因此宽度自适应、高度固定按 7 行算，放在横向滚动里。
 *
 * 点格子把这一天的用量写在下方文字里（没选时显示「点方格查看当天用量」），
 * 与旧 SettingsViewBuilder 的行为一致。
 */
@Composable
@Suppress("FunctionName")
fun UsageHeatmap(
    data: JSONObject?,
    modifier: Modifier = Modifier,
) {
    val weeks = remember(data) { usageHeatmapWeeks(data) }
    var selected by remember(weeks) { mutableStateOf<UsageHeatmapView.Cell?>(null) }
    val colors = rememberHeatmapColors()
    val detail = usageHeatmapDescribe(selected) ?: "点方格查看当天用量"

    Column(modifier) {
        Box(
            Modifier
                .horizontalScroll(rememberScrollState())
                .padding(top = HeatmapLayout.TOP_PAD_DP.dp),
        ) {
            UsageHeatmapGrid(
                weeks = weeks,
                colors = colors,
                onTap = { cell -> selected = cell },
            )
        }
        Text(
            text = detail,
            color = colors.label,
            fontSize = 11.5.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/**
 * 热力图网格本体：固定布局（一列一周），点击时用旧 [hitCell] 的 px 口径判定命中
 * （格间隙不算命中、标签区不算命中），孤立点击才算，滚动/拖动不误触。
 */
@Composable
@Suppress("FunctionName")
private fun UsageHeatmapGrid(
    weeks: List<List<UsageHeatmapView.Cell?>>,
    colors: HeatmapColors,
    onTap: (UsageHeatmapView.Cell?) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle =
        remember(colors.label) {
            TextStyle(color = colors.label, fontSize = HeatmapLayout.LABEL_SP.sp)
        }
    val labelHeight = with(LocalDensity.current) { HeatmapLayout.LABEL_SP.sp.toPx() }
    if (weeks.isEmpty()) {
        Box(
            Modifier
                .width((HeatmapLayout.LEFT_PAD_DP + 120).dp)
                .height((7 * (HeatmapLayout.CELL_DP + HeatmapLayout.ROW_GAP_DP) + HeatmapLayout.BOTTOM_PAD_DP).dp),
        ) {
            Text(
                text = "暂无活跃数据",
                color = colors.label,
                fontSize = HeatmapLayout.TEXT_SP.sp,
                modifier = Modifier.padding(start = HeatmapLayout.LEFT_PAD_DP.dp),
            )
        }
        return
    }
    Canvas(
        Modifier
            .width((HeatmapLayout.LEFT_PAD_DP + weeks.size * (HeatmapLayout.CELL_DP + HeatmapLayout.GAP_DP) + 4).dp)
            .height((7 * (HeatmapLayout.CELL_DP + HeatmapLayout.ROW_GAP_DP) + HeatmapLayout.BOTTOM_PAD_DP).dp)
            .pointerInput(weeks) {
                // 每次点击换算成 px 后交给旧 hitCell（floor + 格间隙不命中，见 #662）。
                detectTapGestures { pos ->
                    val d = density
                    val leftPad = (HeatmapLayout.LEFT_PAD_DP * d).roundToInt()
                    val topPad = (HeatmapLayout.TOP_PAD_DP * d).roundToInt()
                    val cell = (HeatmapLayout.CELL_DP * d).roundToInt()
                    val gap = (HeatmapLayout.GAP_DP * d).roundToInt()
                    val rowGap = (HeatmapLayout.ROW_GAP_DP * d).roundToInt()
                    onTap(hitCell(weeks, pos.x, pos.y, leftPad, topPad, cell, gap, rowGap))
                }
            },
    ) {
        val cell = HeatmapLayout.CELL_DP.dp.toPx()
        val gap = HeatmapLayout.GAP_DP.dp.toPx()
        val rowGap = HeatmapLayout.ROW_GAP_DP.dp.toPx()
        val leftPad = HeatmapLayout.LEFT_PAD_DP.dp.toPx()
        val topPad = HeatmapLayout.TOP_PAD_DP.dp.toPx()
        val corner = HeatmapLayout.RADIUS_DP.dp.toPx()

        // 左侧星期标签：只标周一、周三、周五，避免拥挤。
        for ((row, text) in WEEK_LABELS) {
            val baseline = topPad + row * (cell + rowGap) + cell * 0.85f
            drawText(measurer, text, topLeft = Offset(2.dp.toPx(), baseline - labelHeight), style = labelStyle)
        }

        var lastMonth = -1
        weeks.forEachIndexed { ci, week ->
            val x = leftPad + ci * (cell + gap)
            // 列内第一个非空格子：数据从周中开始时，第 0 行是补齐出来的 null，
            // 只认第 0 行会让首月标签整体右移一周，单周数据则完全不画。
            val firstCell = week.firstOrNull { it != null }
            week.forEachIndexed { ri, cellData ->
                if (ri >= 7) return@forEachIndexed
                val y = topPad + ri * (cell + rowGap)
                val color =
                    if (cellData == null) {
                        colors.empty
                    } else {
                        colors.level[cellData.level.coerceIn(0, 4)]
                    }
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, y),
                    size = Size(cell, cell),
                    cornerRadius = CornerRadius(corner, corner),
                )
                // 列首格的日期用作月份标签，同月只标一次。
                if (cellData != null) {
                    val month =
                        cellData.date
                            .split("-")
                            .getOrNull(1)
                            ?.toIntOrNull() ?: -1
                    if (month > 0 && month != lastMonth && cellData === firstCell) {
                        lastMonth = month
                        drawText(
                            measurer,
                            "${month}月",
                            topLeft = Offset(x, topPad - 4.dp.toPx() - labelHeight),
                            style = labelStyle,
                        )
                    }
                }
            }
        }
    }
}

/** 星期标签：只标周一、周三、周五（行号 0 是周日）。 */
private val WEEK_LABELS: List<Pair<Int, String>> = listOf(1 to "一", 3 to "三", 5 to "五")

/**
 * 解析热力图数据：优先用内核给的 `heatmap`；没有或全是空位就退回 `dailyModelUsage`
 * 按日累加后自己定级（按分位数切四档，避免某一个高峰把其余全压成最浅色）。
 * 与旧 UsageHeatmapView.bind 同口径。
 */
internal fun usageHeatmapWeeks(root: JSONObject?): List<List<UsageHeatmapView.Cell?>> {
    val heat = root?.optJSONObject("heatmap")
    val parsed = if (heat != null) parseUsageHeatmap(heat) else emptyList()
    // 不只看列数为 0（OCR #R1-5）：整份 weeks 全是 null 格时同样没东西可画，也要回退。
    return parsed.takeIf { cols -> cols.any { week -> week.any { it != null } } }
        ?: usageHeatmapFromDaily(root)
}

/** 解析内核给的 `heatmap.weeks[].days[]`（坏周/缺天用空位补齐，保持日历几何）。 */
private fun parseUsageHeatmap(heat: JSONObject): List<List<UsageHeatmapView.Cell?>> {
    val arr = heat.optJSONArray("weeks") ?: return emptyList()
    val out = mutableListOf<List<UsageHeatmapView.Cell?>>()
    for (i in 0 until arr.length()) {
        // 坏周不能整列丢弃：后续列会左移一格，格子与星期行、月份标签全部错位。
        val week = arr.optJSONObject(i)
        if (week == null) {
            out += List(7) { null }
            continue
        }
        val days = week.optJSONArray("days")
        val col = mutableListOf<UsageHeatmapView.Cell?>()
        if (days == null) {
            repeat(7) { col += null }
        } else {
            // 截断到 7：超长的 days 会画出可见但点不中的死格子。
            for (d in 0 until minOf(days.length(), 7)) {
                val cell = days.optJSONObject(d)
                if (cell == null) {
                    col += null
                } else {
                    col +=
                        UsageHeatmapView.Cell(
                            level = cell.optInt("level", 0).coerceIn(0, 4),
                            tokens = cell.optLong("totalTokens", 0),
                            turns = cell.optInt("turnCount", 0),
                            date = cell.optString("date"),
                        )
                }
            }
            // 内核理应给满 7 天，短了就补空位，避免画歪。
            while (col.size < 7) col += null
        }
        out += col
    }
    return out
}

/** 没有 heatmap 时，从 dailyModelUsage 自行聚合并定级。 */
private fun usageHeatmapFromDaily(root: JSONObject?): List<List<UsageHeatmapView.Cell?>> {
    val daily = root?.optJSONArray("dailyModelUsage") ?: return emptyList()
    val byDate = linkedMapOf<String, Long>()
    val byDateTurns = linkedMapOf<String, Int>()
    for (i in 0 until daily.length()) {
        val day = daily.optJSONObject(i) ?: continue
        val date = day.optString("date")
        if (date.isEmpty()) continue
        var sum = 0L
        var modelTurns = 0
        day.optJSONArray("models")?.let { ms ->
            for (j in 0 until ms.length()) {
                val m = ms.optJSONObject(j) ?: continue
                sum += m.optLong("totalTokens", 0)
                modelTurns += m.optInt("turnCount", 0)
            }
        }
        // 回合数口径与 heatmap 路径一致（parseHeatmapWeeks 读 turnCount）：优先日级 turnCount，
        // 缺失时用各模型之和。
        val turns = if (day.has("turnCount")) day.optInt("turnCount", 0) else modelTurns
        // 日期键归一化（OCR low #827）：数据里可能出现 2026-1-5 这种不补零写法，
        // 统一过一遍 parse/format；解析失败的行必须丢弃（OCR #R1-4）。
        val parsedDay = parseHeatmapDate(date, Calendar.getInstance()) ?: continue
        val key = formatHeatmapDate(parsedDay)
        byDate[key] = (byDate[key] ?: 0L) + sum
        byDateTurns[key] = (byDateTurns[key] ?: 0) + turns
    }
    if (byDate.isEmpty()) return emptyList()

    // 用非零值的三分位切 1/2/3 档，最高档给 4，避免单日尖峰压平其余。
    val positive = byDate.values.filter { it > 0 }.sorted()

    fun threshold(q: Double): Long = if (positive.isEmpty()) 0L else positive[((positive.size - 1) * q).toInt()]

    val t1 = threshold(0.25)
    val t2 = threshold(0.5)
    val t3 = threshold(0.75)

    val levelOf = quantileLeveler(positive, t1, t2, t3)

    // 按日历补齐：从第一天的所在周开始，到最后的日期结束。
    val first = byDate.keys.minOrNull() ?: return emptyList()
    val last = byDate.keys.maxOrNull() ?: return emptyList()
    val cal = Calendar.getInstance()
    val start = parseHeatmapDate(first, cal) ?: return emptyList()
    // 退到那一周的周日，保证第一列从周日开始。
    val begin = start.clone() as Calendar
    begin.add(Calendar.DAY_OF_MONTH, -(begin.get(Calendar.DAY_OF_WEEK) - 1))
    val end = parseHeatmapDate(last, cal) ?: return emptyList()

    val out = mutableListOf<List<UsageHeatmapView.Cell?>>()
    var col = mutableListOf<UsageHeatmapView.Cell?>()
    val cursor = begin.clone() as Calendar
    while (!cursor.after(end) || col.isNotEmpty()) {
        val key = formatHeatmapDate(cursor)
        val v = byDate[key] ?: 0L
        // 首周从周日开始、末周补齐到周六：这两段里有日期根本不在统计范围内。
        // 发 null 而不是 level=0 的格子，否则点上去会显示「无活动」。
        col += heatCellFor(key, first, last, v, byDateTurns[key] ?: 0, levelOf)
        if (col.size == 7) {
            out += col
            col = mutableListOf()
            // 整周都在统计区间之后就可以收尾。
            if (cursor.after(end)) break
        }
        cursor.add(Calendar.DAY_OF_MONTH, 1)
    }
    if (col.isNotEmpty()) {
        while (col.size < 7) col += null
        out += col
    }
    return out
}

private fun parseHeatmapDate(
    s: String,
    cal: Calendar,
): Calendar? =
    runCatching {
        val parts = s.split("-")
        if (parts.size != 3) return@runCatching null
        (cal.clone() as Calendar).apply {
            clear()
            // 关掉宽松模式（OCR #R1-1）：默认 lenient 会把 2026-02-31 滚成 3 月。
            isLenient = false
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
            // 非宽松模式的字段校验是懒执行的，这里主动触发一次。
            getTimeInMillis()
        }
    }.getOrNull()

private fun formatHeatmapDate(cal: Calendar): String {
    val m = cal.get(Calendar.MONTH) + 1
    val d = cal.get(Calendar.DAY_OF_MONTH)
    return "${cal.get(Calendar.YEAR)}-${if (m < 10) "0$m" else "$m"}-${if (d < 10) "0$d" else "$d"}"
}

/** 某格的描述文字（与旧 UsageHeatmapView.describe 同口径）。 */
internal fun usageHeatmapDescribe(cell: UsageHeatmapView.Cell?): String? {
    if (cell == null) return null
    val tokens = CodaExtras.formatCount(cell.tokens)
    return if (cell.tokens <= 0) {
        "${cell.date} · 无活动"
    } else {
        "${cell.date} · $tokens Token" + if (cell.turns > 0) " · ${cell.turns} 回合" else ""
    }
}

// ---------------------------------------------------------------------------------------------
// ProgressLog：带日志的进度面板
// ---------------------------------------------------------------------------------------------

/** 进度日志的一行。 */
data class ProgressLogLine(
    val text: String,
    val emphasis: Boolean = false,
    val id: Long = 0L,
)

/**
 * 进度日志的状态：追加行、原地更新最后一行、结束进度条。
 *
 * 与旧 ProgressLogView 的语义一致：
 * - [append] 忽略空行，保留最多 [MAX_LINES] 行（超出从头部删，保留最新的行）；
 * - [finish] 停掉进度条（之后只留日志）；
 * - [updateLastLine] 原地改最后一行（下载进度这类高频回调用它，避免把前面所有步骤挤出可视区）。
 *
 * 调用方约定：`append` 一行后若要原地更新，用 [updateLastLine]（等价于旧版
 * `lastLine().text = ...`，但不需要持有行控件）。
 */
class ProgressLogState {
    /** 已追加的行（追踪状态列表，Compose 读它自动重组）。 */
    private val backing = mutableStateListOf<ProgressLogLine>()

    /** 对外只读的行列表。 */
    val lines: List<ProgressLogLine> get() = backing

    /** 是否还在展示进度条；[finish] 后为 false。 */
    var running: Boolean by mutableStateOf(true)
        private set

    private var nextId = 0L

    /** 追加一行；空串/全空白忽略。超出 [MAX_LINES] 时从头部删。 */
    fun append(
        text: String,
        emphasis: Boolean = false,
    ) {
        if (text.isBlank()) return
        backing.add(ProgressLogLine(text, emphasis, nextId++))
        while (backing.size > MAX_LINES) backing.removeAt(0)
    }

    /** 过程结束：停掉进度条并移除它，只留日志。 */
    fun finish() {
        running = false
    }

    /** 原地更新最后一行；没有行时自动追加一行（保留该行的 emphasis）。 */
    fun updateLastLine(text: String) {
        if (text.isBlank()) return
        val last = backing.lastOrNull()
        if (last == null) {
            append(text)
        } else {
            backing[backing.lastIndex] = last.copy(text = text)
        }
    }

    /** 清除全部日志并恢复进度条（复用同一个 state 开始新一轮时用）。 */
    fun reset() {
        backing.clear()
        running = true
    }

    companion object {
        /** 保留的最大行数。再多也不会让视图无限长。 */
        const val MAX_LINES: Int = 80
    }
}

/**
 * 带日志的进度面板：MD3 不确定进度条（启动后一直跑，[ProgressLogState.finish] 后消失）
 * + 可滚动的日志区（新行追加时若用户本就贴着底部才跟随滚动，往上翻看旧步骤时不打扰）。
 *
 * 进度条用 LinearProgressIndicator（不确定模式）：色块在轨道里来回游走，
 * 就是系统 APK 安装界面那种形态；自绘位移公式在相位切换处会瞬移（旧实现已换掉）。
 */
@Composable
@Suppress("FunctionName")
fun ProgressLog(
    state: ProgressLogState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val listState = rememberScrollState()
    // 追加新行时：只有本来就贴着底部才跟随滚动（用户往上翻时不拽回底部）。
    LaunchedEffect(state.lines.size) {
        if (listState.value >= listState.maxValue - 8) {
            listState.animateScrollTo(listState.maxValue)
        }
    }
    Column(modifier.fillMaxWidth()) {
        if (state.running) {
            LinearProgressIndicator(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .progressSemantics(),
                color = scheme.primary,
                trackColor = scheme.surfaceVariant,
                strokeCap = StrokeCap.Butt,
                gapSize = 0.dp,
            )
        }
        // 这里通常在 ComposeCodaSheet 的内容区（外层已是 verticalScroll）：竖直可滚动组件
        // 被无限高度约束测量会直接抛 IllegalStateException（#1114）。只有高度有界（独立的
        // 固定高度面板）时才启用内层滚动；无界时交给外层滚动，不再套第二层。
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val innerScroll =
                if (constraints.hasBoundedHeight) Modifier.fillMaxWidth().verticalScroll(listState) else Modifier.fillMaxWidth()
            Column(innerScroll) {
                state.lines.forEach { line ->
                    // 每行有稳定 key：原地更新最后一行（updateLastLine）时不重建整列。
                    key(line.id) {
                        Text(
                            text = line.text,
                            color = if (line.emphasis) scheme.primary else scheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            lineHeight = 13.8.sp,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// CodaBotAvatar：Personal Agent 头像
// ---------------------------------------------------------------------------------------------

/**
 * Personal Agent 头像：有图片显示图片（圆角裁切、centerCrop），没有则回落同一皮肤的
 * 像素形象（旧 CodaBotAvatar.onDraw 的兜底：primaryContainer 底 + 像素网格）。
 *
 * 图片按目标尺寸采样解码（旧实现按总像素预算算 inSampleSize，避免相册大图 OOM）；
 * 解码在后台线程，换头像/换尺寸时旧请求作废。图片加载失败或 uri 非法时回落像素形象。
 */
@Composable
@Suppress("FunctionName")
fun CodaBotAvatar(
    profile: CodaBotProfile,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    // 像素形象的皮肤：按 profile.avatarSkinId 解析（资产缺失时回落默认皮肤）。
    val skin = rememberPetSkin(profile.avatarSkinId)
    // 解码目标尺寸（px）：由布局尺寸决定；未布局前按 36dp 兜底（与旧实现一致）。
    val fallbackPx = with(LocalDensity.current) { 36.dp.roundToPx() }
    val targetPx = remember { mutableIntStateOf(fallbackPx) }
    var bitmap by remember(profile.avatarUri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(profile.avatarUri, targetPx.intValue) {
        val uri = parseAvatarUri(profile.avatarUri)
        if (uri == null) {
            bitmap = null
            return@LaunchedEffect
        }
        val px = targetPx.intValue.coerceAtLeast(1)
        val decoded = withContext(Dispatchers.IO) { decodeAvatarBitmap(context, uri, px) }
        if (decoded == null) {
            AppLog.w("CodaBotAvatar", "头像加载失败 uri=$uri")
        }
        bitmap = decoded
    }
    val corner = 12.dp
    val shape = RoundedCornerShape(corner)
    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded.asImageBitmap(),
            contentDescription = "Coda Bot 头像",
            contentScale = ContentScale.Crop,
            modifier =
                modifier
                    .clip(shape)
                    .onSizeChanged { targetPx.intValue = it.width.coerceAtLeast(1) },
        )
        return
    }
    // 没有图片：primaryContainer 底 + 该皮肤的 base 姿态像素网格（圆角裁切）。
    Canvas(
        modifier
            .clip(shape)
            .onSizeChanged { targetPx.intValue = it.width.coerceAtLeast(1) },
    ) {
        drawRect(color = scheme.primaryContainer)
        val ready = skin
        val grid = avatarGrid(ready)
        if (grid == null || grid.width <= 0 || grid.height <= 0) return@Canvas
        val cell = minOf(size.width / grid.width, size.height / grid.height)
        val left = (size.width - grid.width * cell) / 2f
        val top = (size.height - grid.height * cell) / 2f
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                val ch = grid.charAt(grid.minX + x, grid.minY + y) ?: continue
                val hex = ready.palette[ch.toString()] ?: continue
                drawRect(
                    color = Color(ready.resolveColor(hex, dim = false)),
                    topLeft = Offset(left + x * cell, top + y * cell),
                    size = Size(cell, cell),
                )
            }
        }
    }
}

/** 头像的像素网格缓存（按皮肤 id 缓存，避免每次重组重新合成姿态）。 */
private val avatarGridCache = HashMap<String, PixelGrid?>()

private fun avatarGrid(skin: PetSkin): PixelGrid? = avatarGridCache.getOrPut(skin.id) { skin.gridOf("base") }

/** 解析头像 uri：显式校验 scheme，拒绝畸形输入（本地头像只有 content/file 两类来源）。 */
private fun parseAvatarUri(value: String): android.net.Uri? {
    if (value.isEmpty()) return null
    val parsed = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return null
    return parsed.takeIf { it.scheme != null }
}

/**
 * 后台线程上按 [target] 解码头像：先读边界算采样率，再真正解码一次。
 * 采样率按总像素预算算（目标的 16 倍面积）：极端宽高比两头都照顾不到（旧实现注释）。
 */
private fun decodeAvatarBitmap(
    context: Context,
    uri: android.net.Uri,
    target: Int,
): android.graphics.Bitmap? {
    val resolver = context.contentResolver
    val bounds =
        android.graphics.BitmapFactory
            .Options()
            .apply { inJustDecodeBounds = true }
    val boundsRead =
        runCatching {
            resolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, bounds)
            }
        }.isSuccess
    // 边界读不出来或本身不是有效图片时直接放弃：否则 maxSide = -1、采样恒为 1，
    // 第二次解码会按原尺寸整图解码——正是这个方法要防的 OOM。
    if (!boundsRead || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val w = bounds.outWidth.toLong()
    val h = bounds.outHeight.toLong()
    val targetLong = target.toLong()
    val pixelBudget = targetLong * targetLong * 16
    var sample = 1
    var sampleLong = 1L
    while (w / (sampleLong * 2) * (h / (sampleLong * 2)) > pixelBudget) {
        sample *= 2
        sampleLong *= 2
    }
    val opts =
        android.graphics.BitmapFactory
            .Options()
            .apply { inSampleSize = sample }
    return runCatching {
        resolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        }
    }.getOrNull()
}
