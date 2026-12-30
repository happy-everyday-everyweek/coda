package com.coda.mobileui.ui

import android.content.Context
import android.util.Log
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import com.coda.mobileui.R
import com.coda.mobileui.UsageHeatmapView
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.CodaExtras
import com.coda.mobileui.core.PixelGrid
import com.coda.mobileui.heatCellFor
import com.coda.mobileui.hitCell
import com.coda.mobileui.personal.CodaBotProfile
import com.coda.mobileui.quantileLeveler
import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Calendar
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * 自定义控件迁移到 Jetpack Compose（#1136）。
 *
 * 这里放一组 Canvas 组件：任务状态标记（[StatusMark]）、发送模式条（[SendModeStrip]）、
 * 模型强度滑杆（[StrengthSlider]）、三段弧色块（[PaletteSwatch]）、活跃度热力图
 * （[UsageHeatmap]）与进度日志（[ProgressLog]）。加载指示器（六态 corner-dots）在
 * CornerDots.kt / CornerDotsCanvas.kt；宠物相关拆到 CodaPetWidgets.kt，
 * Markdown 输入框拆到 CodaMarkdownEditor.kt，避免单个文件过长。
 *
 * 约定：
 * - 颜色优先取 MaterialTheme.colorScheme（CodaTheme 已把种子色色板 / 动态取色 / 预设主色
 *   映射进 ColorScheme），成功等 M3 未定义的状态色复用应用的明暗资源；
 * - 动画时长沿用 [Motion] 的三档，自定义控件与面板过渡统一用 [MotionM3]；
 * - 尺寸用 dp、字号用 sp（跟随系统 fontScale，与 BaseActivity 的字体档位一致）。
 */

/** Material3 standard 曲线 cubic-bezier(.2, 0, 0, 1)，与 View 版 PathInterpolator 同曲线。 */
internal val MotionM3: CubicBezierEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/** 没有外部尺寸约束时给组件一个默认尺寸（与旧 View 的 wrap_content 测量结果一致；StatusMark 等仍在用）。 */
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
}

/**
 * 图形沿用 React Bits「Status Mark」（https://reactbits.dev/c/micro/status-mark）。
 * 首帧直接显示当前状态，切换时再过渡。只有 running 需要常驻旋转；在绘制阶段读取动画值，
 * 避免聊天记录里的每一个状态标记每帧都重组。文字描述与形状一同传达状态，不只依赖颜色。
 */
@Composable
@Suppress("FunctionName")
fun StatusMark(
    status: String,
    modifier: Modifier = Modifier,
    inkColor: Color? = null,
) {
    val scheme = MaterialTheme.colorScheme
    // 成功不是 M3 的内置色彩角色；复用应用已有的明/暗工具状态色。
    val targetColor =
        when (status) {
            "done" -> colorResource(R.color.tool_state_done)
            "failed" -> scheme.error
            "running" -> inkColor ?: scheme.primary
            else -> inkColor ?: scheme.onSurfaceVariant
        }
    val description =
        stringResource(
            when (status) {
                "done" -> R.string.tool_state_done
                "failed" -> R.string.tool_state_failed
                "running" -> R.string.tool_state_running
                "cancelled" -> R.string.tool_state_cancelled
                else -> R.string.tool_state_pending
            },
        )

    LaunchedEffect(status) {
        if (status !in StatusMark.KNOWN) {
            // 未知值（如误写 "canceled"）原本会静默落入虚线环分支，这里显式提示便于排查
            Log.w("StatusMark", "未知状态 \"$status\"，将按虚线环（pending）绘制")
        }
    }
    val solid = status == "running" || status == "done" || status == "failed"
    val running = status == "running"
    val showCheck = status == "done"
    val showCross = status == "failed" || status == "cancelled"
    val morph = tween<Float>(Motion.STANDARD.toInt(), easing = MotionM3)
    val fade = tween<Float>(Motion.QUICK.toInt(), easing = MotionM3)
    val mode by animateFloatAsState(if (solid) 1f else 0f, morph, label = "status-mode")
    val arc by animateFloatAsState(if (running) StatusMark.ARC else 1f, morph, label = "status-arc")
    val ringAlpha by animateFloatAsState(if (solid) 1f else StatusMark.MUTED, fade, label = "status-ring")
    val trackStroke by animateFloatAsState(if (running) StatusMark.TRACK_STROKE else 0f, fade, label = "status-track")
    val trackFill by animateFloatAsState(
        if (showCheck || status == "failed") StatusMark.TRACK_FILL else 0f,
        fade,
        label = "status-fill",
    )
    val glyphColor by animateColorAsState(targetColor, tween(Motion.QUICK.toInt(), easing = MotionM3), label = "status-color")
    val checkP by animateFloatAsState(if (showCheck) 1f else 0f, if (showCheck) morph else fade, label = "status-check")
    val crossP by animateFloatAsState(if (showCross) 1f else 0f, if (showCross) morph else fade, label = "status-cross")
    val spin =
        if (running) {
            rememberInfiniteTransition(label = "status-mark-spin").animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(animation = tween(1100, easing = LinearEasing)),
                label = "status-mark-angle",
            )
        } else {
            null
        }

    Canvas(
        modifier
            .defaultSize(StatusMark.SIDE_DP.dp)
            .semantics { stateDescription = description },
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
                startAngle = spin?.value ?: 0f,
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

// ---------------------------------------------------------------------------------------------
// SendMode：长按发送按钮浮出的模式选择条
// ---------------------------------------------------------------------------------------------

/**
 * 三种发送模式的名称（从上到下依次是 Yolo、Build、Chat）。
 *
 * 保留在 object 里是为了调用方仍按 `SendModeView.MODES` 取名字
 * （短按发送默认模式，长按由 [SendModeState] 命中行的标签发送）。
 */
object SendModeView {
    /** 三种发送模式的名称（从上到下依次是 Yolo、Build、Chat）。 */
    val MODES: Array<String> = arrayOf("Yolo", "Build", "Chat")

    /** 行距（点与点之间的距离）= 58dp，与旧 View 的 rowStep 一致。 */
    const val ROW_STEP_DP: Float = 58f

    /** 模式条的外宽：点列 64dp + 标签区 160dp。 */
    const val WIDTH_DP: Float = 224f

    /** 模式条的外高：3 行 × 58dp + 32dp 留白。 */
    const val HEIGHT_DP: Float = 206f

    /** 模式条相对按钮的布局锚点（沿用旧版留白），不用于手势命中。 */
    const val BOTTOM_DOT_CENTER_DP: Float = 161f
}

/** 发送模式只由当前显出的点列决定。默认模式用于初始高亮，不作为拖动的起点或兜底。 */
class SendModeState {
    var selectedIndex: Int by mutableIntStateOf(1)
        private set
    var isCancelling: Boolean by mutableStateOf(false)
        private set
    var visible: Boolean by mutableStateOf(false)
        private set

    private var defaultIndex = 1
    private val dotRows = arrayOfNulls<Rect>(SendModeView.MODES.size)

    fun show(defaultModeIndex: Int) {
        defaultIndex = defaultModeIndex.coerceIn(SendModeView.MODES.indices)
        selectedIndex = defaultIndex
        isCancelling = true
        visible = true
    }

    internal fun placeRow(
        index: Int,
        boundsInWindow: Rect,
    ) {
        if (visible) dotRows[index] = boundsInWindow
    }

    /** 移动和抬手都按实测行中心命中；按钮、行外和布局未就绪一律取消，不能夹到 Yolo。 */
    internal fun updateDrag(positionInWindow: Offset): String? {
        val hit =
            dotRows.indices.singleOrNull { index ->
                val row = dotRows[index] ?: return@singleOrNull false
                val offset = positionInWindow - row.center
                abs(offset.y) < row.height / 2f && abs(offset.x) < row.width / 2f
            }
        isCancelling = hit == null
        selectedIndex = hit ?: defaultIndex
        return hit?.let { SendModeView.MODES[it] }
    }

    fun hide() {
        dotRows.fill(null)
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
    val dimTextColor = MaterialTheme.colorScheme.onSurfaceVariant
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
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (near > 0.5f) FontWeight.Bold else FontWeight.Medium,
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
                        .height(SendModeView.ROW_STEP_DP.dp)
                        .onGloballyPositioned { state.placeRow(index, it.boundsInWindow()) },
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

object StrengthSliderView {
    val LEVELS: List<String> = listOf("轻度", "中", "高", "极高", "Max")
}

/** 把滑杆在给定区间上的位置吸附到最近档位。 */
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
 * 五档强度滑杆。交给 M3 同一套实现处理触摸、焦点/键盘、悬停和无障碍调档；
 * steps 只数首尾之间的刻度。只向调用方报告真实的档位变化。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionName")
fun StrengthSlider(
    level: Int,
    onLevelChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val maxLevel = StrengthSliderView.LEVELS.lastIndex
    val safeLevel = level.coerceIn(0, maxLevel)
    // 同一帧里可能连续收到多个拖动增量，不能等到宿主重组才去重（每次回调都会提交设置）。
    var reportedLevel by remember(safeLevel, enabled) { mutableIntStateOf(safeLevel) }
    val label = stringResource(R.string.strength_label)
    val interactions = remember { MutableInteractionSource() }
    val touchMin = dimensionResource(R.dimen.touch_min)
    val starColor = MaterialTheme.colorScheme.onPrimary
    // 保留 Max 档的星点，但只在切换时短暂绽开，停稳后不再持续调度帧或创建粒子协程。
    val stars by animateFloatAsState(
        targetValue = if (enabled && safeLevel == maxLevel) 1f else 0f,
        animationSpec = tween(Motion.EMPHASIZED.toInt(), easing = MotionM3),
        label = "strength-stars",
    )
    Slider(
        value = safeLevel.toFloat(),
        onValueChange = { value ->
            val target = strengthLevelAtX(value, 0f, maxLevel.toFloat())
            if (enabled && target != reportedLevel) {
                reportedLevel = target
                onLevelChanged(target)
            }
        },
        onValueChangeFinished = { reportedLevel = safeLevel },
        enabled = enabled,
        interactionSource = interactions,
        valueRange = 0f..maxLevel.toFloat(),
        steps = maxLevel - 1,
        modifier =
            modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = label
                    stateDescription = StrengthSliderView.LEVELS[safeLevel]
                },
        thumb = {
            // M3 按滑块的实测高度设置手势和语义范围；只给外层留白仍只有 44dp。
            // 加大占位，不拉伸视觉滑块，并共用按压/悬停的交互源。
            Box(Modifier.heightIn(min = touchMin), contentAlignment = Alignment.Center) {
                SliderDefaults.Thumb(interactionSource = interactions, enabled = enabled)
            }
        },
        track = { slider ->
            SliderDefaults.Track(
                sliderState = slider,
                enabled = enabled,
                modifier =
                    Modifier.drawWithContent {
                        drawContent()
                        if (enabled && safeLevel == maxLevel) drawStrengthStars(starColor, stars)
                    },
            )
        },
    )
}

/** 在四个刻度区间内对称铺开星点，留出刻度和两端滑块的间距。 */
private fun DrawScope.drawStrengthStars(
    color: Color,
    progress: Float,
) {
    val cell = size.width / StrengthSliderView.LEVELS.lastIndex
    if (cell < 32.dp.toPx()) return
    val ink = color.copy(alpha = 0.7f * progress)
    repeat(StrengthSliderView.LEVELS.lastIndex) { index ->
        val x = (index + 0.5f) * cell
        val dy = size.height * 0.18f * progress
        val dx = cell * 0.2f * progress
        drawCircle(ink, 1.dp.toPx(), Offset(x - dx, center.y + dy))
        drawCircle(ink, 1.5.dp.toPx(), Offset(x, center.y - dy))
        drawCircle(ink, 0.8.dp.toPx(), Offset(x + dx, center.y))
    }
}

/** 等色板计算结果的上限（毫秒）：计算失败时 PaletteState.request 不回调，靠它兜底避免挂起。 */
private const val PALETTE_REQUEST_TIMEOUT_MS: Long = 10_000L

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

    /** 网格总高：上方留白 + 7 行 + 底部留白，与旧 UsageHeatmapView.onMeasure 同口径。 */
    fun gridHeightDp(): Int = TOP_PAD_DP + 7 * (CELL_DP + ROW_GAP_DP) + BOTTOM_PAD_DP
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
                .horizontalScroll(rememberScrollState()),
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
                .height(HeatmapLayout.gridHeightDp().dp),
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
            .height(HeatmapLayout.gridHeightDp().dp)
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
                            topLeft = Offset(x, (topPad - 4.dp.toPx() - labelHeight).coerceAtLeast(0f)),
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
    Column(modifier.fillMaxWidth()) {
        if (state.running) {
            // 使用 M3 默认圆角、轨道间隙、主题色与不确定进度语义。
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
        }
        // 这里通常在 ComposeCodaSheet 的内容区（外层已是 verticalScroll）：竖直可滚动组件
        // 被无限高度约束测量会直接抛 IllegalStateException（#1114）。只有高度有界（独立的
        // 固定高度面板）时才启用内层滚动；无界时交给外层滚动，不再套第二层。
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val innerScroll =
                if (constraints.hasBoundedHeight) Modifier.verticalScroll(rememberLogScrollState(state)) else Modifier
            Column(Modifier.fillMaxWidth().then(innerScroll)) {
                state.lines.forEach { line ->
                    // 每行有稳定 key：原地更新最后一行（updateLastLine）时不重建整列。
                    key(line.id) {
                        Text(
                            text = line.text,
                            color = if (line.emphasis) scheme.primary else scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (line.emphasis) FontWeight.Medium else FontWeight.Normal,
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

/** 观察实测高度：新行重组时还不知道新底部，换行、原地更新、行数到顶也可能改变它。 */
@Composable
private fun rememberLogScrollState(state: ProgressLogState): ScrollState {
    val scroll = key(state) { rememberScrollState() }
    val tolerance = with(LocalDensity.current) { 8.dp.roundToPx() }
    LaunchedEffect(scroll, tolerance) {
        var previousMax = scroll.maxValue
        var following: Job? = null
        snapshotFlow { scroll.maxValue }.collect { max ->
            val atBottom = scroll.value >= previousMax - tolerance
            previousMax = max
            // 快速追加时接续旧动画；用户接管滚动会取消动画，不再把用户拽回底部。
            if (following?.isActive == true || (atBottom && !scroll.isScrollInProgress)) {
                following?.cancel()
                if (scroll.value < max) {
                    following = launch { scroll.animateScrollTo(max, tween(Motion.STANDARD.toInt(), easing = MotionM3)) }
                }
            }
        }
    }
    return scroll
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
    // 图片加载成功时离开像素兜底的组合，同时作废在途的皮肤请求。
    val skin = rememberPetSkin(profile.avatarSkinId)
    // 网格随皮肤实例缓存：占位皮肤与真实内置 Clawd 同 id，不能用 id 缓存空网格。
    val avatarGrid = remember(skin) { skin.gridOf("base") }
    // 没有图片：primaryContainer 底 + 该皮肤的 base 姿态像素网格（圆角裁切）。
    Canvas(
        modifier
            .clip(shape)
            .onSizeChanged { targetPx.intValue = it.width.coerceAtLeast(1) },
    ) {
        drawRect(color = scheme.primaryContainer)
        val ready = skin
        val grid = avatarGrid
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
