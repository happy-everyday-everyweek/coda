package com.coda.mobileui.workspace

import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import com.coda.mobileui.ui.MotionM3
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Git 提交画布的状态（#1136 起绘制在 Compose 里，不再是一个自定义 View）。
 *
 * 几何量先按 dp 算成「世界坐标」，绘制时统一平移 + 缩放投影到屏幕；触摸再反向换算回
 * 世界坐标。这样缩放时不需要改任何布局尺寸。状态里只放数据与几何，动画进度由 Composable
 * 侧的 Animatable 驱动。
 */
internal class GitCanvasState {
    /**
     * 提交列表，顺序是 git log 给的拓扑序（新的在前）。
     *
     * 必须是 Compose 状态：背景刷新写入后要触发画布重绘（视口不动时 clampOffsets
     * 可能不改变 offset/scale，不能只靠那些状态触发失效）。
     */
    private var commitsState by mutableStateOf(emptyList<Git.Commit>())
    var commits: List<Git.Commit>
        get() = commitsState
        set(value) {
            if (value == commitsState) return
            val oldLaneCount = laneCount
            commitsState = value
            rebuildLanes()
            if (oldLaneCount != laneCount && !transformed) fitTo(selected)
            // 提交集变了，worldWidth/worldHeight 跟着变；不重新夹一次偏移，
            // 视口可能落在新图外面，刷新后只看到空白直到用户拖动。
            clampOffsets()
        }

    /** 当前选中的提交哈希，画一圈描边表示。切换时做一次收拢，别直接跳。 */
    var selected: String? by mutableStateOf(null)
    var pressed: String? by mutableStateOf(null)

    /** 需要突出显示的提交（合并目标的候选分支尖端）。 */
    var candidates: Set<String> by mutableStateOf(emptySet())

    /** 压暗非候选的行：进入"现在只该选这些"的步骤时用。渐变到目标值，不要瞬变。 */
    var dimOthers by mutableStateOf(false)

    /** 点中某个提交。 */
    var onPick: ((Git.Commit) -> Unit)? = null

    /** 点中空白处，用于取消选中。 */
    var onClearPick: (() -> Unit)? = null

    /** 用户偏离初始视口后才提供复位操作。 */
    var transformed by mutableStateOf(false)
        private set

    /** 合并完成之类的成功动作：在某个提交上放一次扩散环，给结果一个落点。 */
    var pulseHash: String? by mutableStateOf(null)
        private set
    var pulseTick by mutableIntStateOf(0)
        private set

    fun pulse(hash: String) {
        pulseHash = hash
        pulseTick++
    }

    /** 小地图出现的触发计数：拖动/缩放时自增，画布据此淡入小地图并延时淡出。 */
    var miniTick by mutableIntStateOf(0)
        private set

    // ---------------------------------------------------------------- 世界尺寸

    private val density: Float get() = densityProvider()
    private val scaledDensity: Float get() = scaledDensityProvider()

    /** 由 Composable 注入的密度（状态本身不持有 Context）。 */
    var densityProvider: () -> Float = { 1f }
    var scaledDensityProvider: () -> Float = { 1f }

    val rowHeight: Float get() = 64f * maxOf(density, scaledDensity)
    val laneWidth: Float get() = 26f * density
    val leftPad: Float get() = 18f * density
    val rightPad: Float get() = 20f * density
    val nodeRadius: Float get() = 5.5f * density

    val worldWidth: Float get() = maxOf(viewWidth.toFloat(), leftPad + laneCount * laneWidth + 250f * density + rightPad)
    val worldHeight: Float get() = commits.size * rowHeight + 32f * density

    // ---------------------------------------------------------------- 泳道

    var laneOf: IntArray = IntArray(0)
        private set
    var rowOf: Map<String, Int> = emptyMap()
        private set
    var laneCount: Int = 1
        private set
    private var edgePairs: IntArray = IntArray(0)
    private var firstEdge: IntArray = IntArray(0)

    private fun rebuildLanes() {
        // 算法在 GitLanes 里（有单测覆盖合并/重复父/浅克隆等形状），这里只取结果。
        val layout = GitLanes.assign(commits.map { it.hash to it.parents })
        rowOf = layout.rowOf
        laneOf = layout.laneOf
        laneCount = layout.laneCount
        rebuildEdges()
    }

    private fun rebuildEdges() {
        // --topo-order 保证子行在父行之前，忽略截断边和异常回边。
        val pairs = IntArray(commits.sumOf { it.parents.size } * 2)
        var size = 0
        commits.forEachIndexed { row, commit ->
            for (parent in commit.parents) {
                val parentRow = rowOf[parent] ?: continue
                if (parentRow <= row) continue
                pairs[size++] = row
                pairs[size++] = parentRow
            }
        }
        edgePairs = if (pairs.size == size) pairs else pairs.copyOf(size)
        // 滚到历史末尾无需逐帧跳过几千条已结束的边；保留跨越视口的长合并线。
        var start = 0
        firstEdge =
            IntArray(commits.size) { row ->
                while (start < size && pairs[start + 1] < row) start += 2
                start
            }
    }

    fun firstEdgeAt(row: Int): Int = firstEdge[row]

    fun edgeAt(index: Int): Int = edgePairs.getOrElse(index) { 0 }

    fun edgeCount(): Int = edgePairs.size

    // ---------------------------------------------------------------- 视口

    var scale by mutableFloatStateOf(1f)
    var offsetX by mutableFloatStateOf(0f)
    var offsetY by mutableFloatStateOf(0f)
    var minScale: Float = 0.3f
    var maxScale: Float = 2.5f
    var viewWidth by mutableIntStateOf(0)
        private set
    var viewHeight by mutableIntStateOf(0)
        private set
    private var positioned = false
    private var pendingFocus: String? = null

    fun onSizeChanged(
        w: Int,
        h: Int,
    ) {
        val oldW = viewWidth
        val oldH = viewHeight
        viewWidth = w
        viewHeight = h
        if (!positioned || oldW != w) {
            if (positioned) pendingFocus = selected
            applyFit()
        } else {
            // 面板展开时只挪动刚被遮住的选中行，不把用户已拖走的提交拉回屏幕。
            val row = selected?.let(rowOf::get)
            if (row != null && h < oldH) {
                val center = offsetY + (row + 0.5f) * rowHeight * scale
                if (center in 0f..oldH.toFloat()) {
                    offsetY -= (center + min(rowHeight * scale, h.toFloat()) / 2f - h).coerceAtLeast(0f)
                }
            }
            clampOffsets()
        }
    }

    /** 重新按宽度铺满，并（可选）把某个提交放到视野中央。 */
    fun fitTo(focus: String? = null) {
        pendingFocus = focus
        applyFit()
    }

    private fun applyFit() {
        if (viewWidth <= 0) return
        val fit = viewWidth / worldWidth
        minScale = (fit * 0.62f).coerceAtLeast(0.12f)
        maxScale = (fit * 3.4f).coerceAtLeast(1.8f)
        // 泳道很多也要保留可读字号；右侧提交信息优先露出，可横拖看完整图。
        transformed = false
        scale = fit.coerceAtLeast(0.82f)
        offsetX = viewWidth - worldWidth * scale
        offsetY = 16f * density
        positioned = true
        // 只在第一次铺满时按 pendingFocus 定位；之后用户自己拖到哪就留在哪。
        pendingFocus?.let { rowOf[it] }?.let { focusRow(it) }
        pendingFocus = null
        clampOffsets()
    }

    private fun focusRow(row: Int) {
        offsetY = viewHeight / 2f - (row * rowHeight + rowHeight / 2f) * scale
    }

    private fun clampOffsets() {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val w = worldWidth * scale
        val h = worldHeight * scale
        // 宽度已铺满时锁住横轴，垂直拖动不再左右晃动。
        offsetX =
            if (w <= viewWidth + 1f) {
                (viewWidth - w) / 2f
            } else {
                offsetX.coerceIn(viewWidth - w, 0f)
            }
        val bottom = viewHeight.toFloat()
        offsetY =
            if (h + 14f * density <= bottom) {
                14f * density
            } else {
                offsetY.coerceIn(bottom - h - 8f * density, 8f * density)
            }
    }

    fun onTransform(
        focusX: Float,
        focusY: Float,
        panX: Float,
        panY: Float,
        zoom: Float,
    ) {
        val startX = offsetX
        val startY = offsetY
        val startScale = scale
        if (zoom != 1f) {
            val next = (scale * zoom).coerceIn(minScale, maxScale)
            if (next != scale) {
                val worldX = (focusX - offsetX) / scale
                val worldY = (focusY - offsetY) / scale
                scale = next
                offsetX = focusX - worldX * scale
                offsetY = focusY - worldY * scale
            }
        }
        offsetX += panX
        offsetY += panY
        clampOffsets()
        if (offsetX != startX || offsetY != startY || startScale != scale) {
            transformed = true
            miniTick++
        }
    }

    fun hit(
        screenX: Float,
        screenY: Float,
    ): Git.Commit? {
        val worldX = (screenX - offsetX) / scale
        val worldY = (screenY - offsetY) / scale
        if (worldX !in 0f..worldWidth || worldY < 0f) return null
        return commits.getOrNull((worldY / rowHeight).toInt())
    }

    fun onTap(
        screenX: Float,
        screenY: Float,
    ) {
        val commit = hit(screenX, screenY)
        if (commit == null) onClearPick?.invoke() else onPick?.invoke(commit)
    }

    /** 读屏可逐条定位提交；合并选择时仅遍历可见的候选集合。 */
    fun step(direction: Int): Boolean {
        if (direction != 1 && direction != -1) return false
        val current = selected?.let(rowOf::get)
        var next = if (current == null) 0 else current + direction
        while (next in commits.indices) {
            val commit = commits[next]
            if (!dimOthers || commit.hash in candidates) {
                focusRow(next)
                clampOffsets()
                onPick?.invoke(commit)
                return true
            }
            next += direction
        }
        return false
    }

    // ---------------------------------------------------------------- 文字

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    /**
     * 提交时间戳 → 展示串。同一个提交的时间不会变，格式化没必要每帧重做（#529）。
     * 上限与可见行数同量级，超出就整体清空，避免长仓库下无界增长。
     */
    private val timeTextCache = HashMap<Long, String>()

    fun timeTextOf(epochSeconds: Long): String {
        // getOrPut 的默认 lambda 不得改 map（OCR #825）：HashMap 插入后的
        // 结构修改检查会在超 512 条时抛 ConcurrentModificationException。
        if (timeTextCache.size > 512) timeTextCache.clear()
        return timeTextCache.getOrPut(epochSeconds) {
            timeFormat.format(Date(epochSeconds * 1000L))
        }
    }

    /** 读屏摘要：整体说明这张图有多少提交、最新一条是什么。 */
    fun summary(): String =
        if (commits.isEmpty()) {
            "提交图：暂无提交"
        } else {
            val row = selected?.let(rowOf::get)
            val commit = commits[row ?: 0]
            val position = if (row == null) "最新一条" else "已选择第 ${row + 1} 条"
            "提交图：共 ${commits.size} 条提交，$position ${commit.hash.take(7)}，${commit.subject} ${commit.refs}"
        }

    /** 同一泳道的节点和连线共用颜色，不能用每个提交各不相同的 hash 取色。 */
    fun colorIndex(row: Int): Int = laneOf[row] % 3
}

/** 画布用的一组 Android Paint：常驻复用，避免拖动时每帧新建对象。 */
private class GitCanvasPaints(
    density: Float,
    scaledDensity: Float,
) {
    val linePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
        }
    val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val ringPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
        }
    val titlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f * scaledDensity
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSubpixelText = true
        }
    val smallPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * scaledDensity
            isSubpixelText = true
        }
    val refPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * scaledDensity
            isSubpixelText = true
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    val rowLinePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.6f * density
        }
    val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val miniFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val miniBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    val miniDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val miniViewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    val path = Path()
    val rowRect = RectF()
    val miniRect = RectF()
}

/**
 * Git 提交画布（Compose 版，#1136）。
 *
 * 双指捏合改缩放、单指拖动改位置；点提交选中、点空白取消。右上角的小地图在移动过程中
 * 出现，停下后自己淡出。泳道与引用标签使用主题色，文字走 Android Paint。
 */
@Composable
@Suppress("FunctionName")
internal fun GitCanvas(
    state: GitCanvasState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    state.densityProvider = { density.density }
    state.scaledDensityProvider = { density.density * density.fontScale }
    val surfaceColor = scheme.surface.toArgb()
    val onSurfaceColor = scheme.onSurface.toArgb()
    val variantColor = scheme.onSurfaceVariant.toArgb()
    val outlineColor = scheme.outlineVariant.toArgb()
    val primaryColor = scheme.primary.toArgb()
    val miniBgColor = scheme.surfaceContainerLow.toArgb()
    val laneColors = remember(scheme) { intArrayOf(primaryColor, scheme.tertiary.toArgb(), scheme.secondary.toArgb()) }
    val paints = remember(density) { GitCanvasPaints(density.density, density.density * density.fontScale) }

    val selectionProgress = remember(state) { Animatable(1f) }
    LaunchedEffect(state) {
        snapshotFlow { state.selected }.drop(1).collectLatest {
            selectionProgress.snapTo(0f)
            selectionProgress.animateTo(1f, tween(Motion.PANEL_MS.toInt(), easing = MotionM3))
        }
    }
    val pulseProgress = remember(state) { Animatable(1f) }
    LaunchedEffect(state) {
        snapshotFlow { state.pulseTick }.drop(1).collectLatest {
            pulseProgress.snapTo(0f)
            pulseProgress.animateTo(1f, tween(Motion.LARGE_MS.toInt(), easing = MotionM3))
        }
    }
    val dimProgress =
        animateFloatAsState(
            if (state.dimOthers) 1f else 0f,
            tween(Motion.SETTLE_MS.toInt(), easing = MotionM3),
            label = "gitCandidates",
        )
    // 每帧拖动只重置隐藏计时，避免不停取消正在进行的淡入。
    var miniVisible by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state) {
        snapshotFlow { state.miniTick }.drop(1).collectLatest {
            miniVisible = true
            delay(1200)
            miniVisible = false
        }
    }
    val miniAlpha =
        animateFloatAsState(
            if (miniVisible) 1f else 0f,
            tween(if (miniVisible) Motion.TAP_MS.toInt() else Motion.PANEL_MS.toInt(), easing = MotionM3),
            label = "gitOverview",
        )

    Canvas(
        modifier =
            modifier
                .clipToBounds()
                .onSizeChanged { state.onSizeChanged(it.width, it.height) }
                .semantics {
                    contentDescription = state.summary()
                    customActions =
                        listOf(
                            CustomAccessibilityAction("选择下一条提交") { state.step(1) },
                            CustomAccessibilityAction("选择上一条提交") { state.step(-1) },
                        )
                }.pointerInput(state) {
                    detectTapGestures(
                        onPress = { offset ->
                            state.pressed = state.hit(offset.x, offset.y)?.hash
                            try {
                                tryAwaitRelease()
                            } finally {
                                state.pressed = null
                            }
                        },
                        onTap = { offset -> state.onTap(offset.x, offset.y) },
                    )
                }.pointerInput(state) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        state.onTransform(centroid.x, centroid.y, pan.x, pan.y, zoom)
                    }
                },
    ) {
        drawGitCanvas(
            state = state,
            surfaceColor = surfaceColor,
            onSurfaceColor = onSurfaceColor,
            variantColor = variantColor,
            outlineColor = outlineColor,
            primaryColor = primaryColor,
            miniBgColor = miniBgColor,
            laneColors = laneColors,
            paints = paints,
            selectedProgress = selectionProgress.value,
            pulseProgress = pulseProgress.value,
            dimProgress = dimProgress.value,
            miniAlpha = miniAlpha.value,
        )
    }
}

/** 画布主体：与原 GitCanvasView.onDraw 同一套绘制顺序与几何。 */
@Suppress("LongParameterList")
private fun DrawScope.drawGitCanvas(
    state: GitCanvasState,
    surfaceColor: Int,
    onSurfaceColor: Int,
    variantColor: Int,
    outlineColor: Int,
    primaryColor: Int,
    miniBgColor: Int,
    laneColors: IntArray,
    paints: GitCanvasPaints,
    selectedProgress: Float,
    pulseProgress: Float,
    dimProgress: Float,
    miniAlpha: Float,
) {
    val canvas = drawContext.canvas.nativeCanvas
    val d = density
    val width = size.width
    val height = size.height
    canvas.drawColor(surfaceColor)
    val commits = state.commits
    if (commits.isEmpty()) return
    val rowHeight = state.rowHeight
    val scale = state.scale
    val offsetX = state.offsetX
    val offsetY = state.offsetY
    val worldWidth = state.worldWidth
    val worldHeight = state.worldHeight
    val leftPad = state.leftPad
    val laneWidth = state.laneWidth
    val rightPad = state.rightPad
    val nodeRadius = state.nodeRadius
    val first = (-offsetY / scale / rowHeight).toInt().coerceIn(0, commits.size - 1)
    val last = ((height - offsetY) / scale / rowHeight).toInt().coerceIn(0, commits.size - 1)
    val from = (first - 2).coerceAtLeast(0)
    val to = (last + 2).coerceAtMost(commits.size - 1)
    if (to < from) return

    fun textLeft(): Float = leftPad + state.laneCount * laneWidth + 10f * d

    fun laneColorOf(row: Int): Int = laneColors[state.colorIndex(row)]

    canvas.save()
    canvas.translate(offsetX, offsetY)
    canvas.scale(scale, scale)
    canvas.clipRect(0f, 0f, worldWidth, worldHeight)

    // 行分隔线
    paints.rowLinePaint.color = withAlpha(outlineColor, 0.5f)
    for (row in from..to) {
        val top = row * rowHeight
        canvas.drawLine(textLeft(), top, worldWidth - rightPad, top, paints.rowLinePaint)
    }

    // 父子边
    var i = state.firstEdgeAt(from)
    val edgeCount = state.edgeCount()
    while (i < edgeCount) {
        val childRow = state.edgeAt(i)
        val parentRow = state.edgeAt(i + 1)
        i += 2
        if (childRow > to) break
        if (parentRow < from) continue
        val lane = state.laneOf.getOrElse(childRow) { 0 }
        val startX = leftPad + lane * laneWidth + laneWidth / 2f
        val startY = childRow * rowHeight + rowHeight / 2f
        paints.linePaint.color = withAlpha(laneColorOf(parentRow), 0.72f - 0.42f * dimProgress)
        val parentLane = state.laneOf.getOrElse(parentRow) { lane }
        val endX = leftPad + parentLane * laneWidth + laneWidth / 2f
        val endY = parentRow * rowHeight + rowHeight / 2f
        if (lane == parentLane) {
            canvas.drawLine(startX, startY, endX, endY, paints.linePaint)
        } else {
            // 父泳道已被预留，离开子节点就并线。跨数百行的长边不再斜穿中间节点。
            val joinY = startY + (endY - startY).coerceIn(-rowHeight, rowHeight) * 0.8f
            val bend = (startY + joinY) / 2f
            paints.path.rewind()
            paints.path.moveTo(startX, startY)
            paints.path.cubicTo(startX, bend, endX, bend, endX, joinY)
            paints.path.lineTo(endX, endY)
            canvas.drawPath(paints.path, paints.linePaint)
        }
    }

    // 提交节点与文字
    val left = textLeft()
    val available = (worldWidth - rightPad - left).coerceAtLeast(60f * d)
    for (row in from..to) {
        val commit = commits[row]
        val lane = state.laneOf.getOrElse(row) { 0 }
        val top = row * rowHeight
        val midY = top + rowHeight / 2f
        val centerX = leftPad + lane * laneWidth + laneWidth / 2f
        val selectedRow = commit.hash == state.selected
        val candidate = commit.hash in state.candidates
        // 选择步骤里只让候选保持正常亮度，其余按进度压暗——视线自然落到能点的地方。
        val factor =
            if (!candidate && !selectedRow) {
                1f - (1f - 0.28f) * dimProgress
            } else {
                1f
            }

        if (selectedRow || state.pressed == commit.hash) {
            paints.highlightPaint.color = withAlpha(primaryColor, if (selectedRow) 0.13f * selectedProgress else 0.08f)
            paints.rowRect.set(4f * d, top + 2f * d, worldWidth - 6f * d, top + rowHeight - 2f * d)
            canvas.drawRoundRect(paints.rowRect, 10f * d, 10f * d, paints.highlightPaint)
        }

        // 直接跟随 factor：压暗动画从 1 平滑降到 0.28，
        // 写死 0.35 会让非候选节点在动画一开始就跳一下。
        paints.nodePaint.color = surfaceColor
        canvas.drawCircle(centerX, midY, nodeRadius + 2f * d, paints.nodePaint)
        paints.nodePaint.color = withAlpha(laneColorOf(row), factor)
        canvas.drawCircle(centerX, midY, nodeRadius, paints.nodePaint)
        if (commit.parents.size > 1) {
            paints.nodePaint.color = surfaceColor
            canvas.drawCircle(centerX, midY, nodeRadius * 0.48f, paints.nodePaint)
        }
        if (candidate) {
            // 候选：一圈更亮的环，和"已选中"的实心环区分开；跟随压暗进度淡入。
            paints.ringPaint.color = withAlpha(primaryColor, 0.25f + 0.65f * dimProgress)
            canvas.drawCircle(centerX, midY, nodeRadius + 5f * d, paints.ringPaint)
        }
        if (selectedRow) {
            // 描边从远处收到位：点下去时有一个"吸附"的观感，不是直接出现。
            paints.ringPaint.color = withAlpha(primaryColor, selectedProgress)
            canvas.drawCircle(
                centerX,
                midY,
                nodeRadius + d * (7f - 3.5f * selectedProgress),
                paints.ringPaint,
            )
        }
        if (commit.hash == state.pulseHash && pulseProgress < 1f) {
            // 成功动作的落点：一圈向外扩散并淡出的环。
            paints.ringPaint.strokeWidth = 2f * d
            paints.ringPaint.color = withAlpha(primaryColor, (1f - pulseProgress) * 0.9f)
            canvas.drawCircle(
                centerX,
                midY,
                nodeRadius + 4f * d + 26f * d * pulseProgress,
                paints.ringPaint,
            )
            paints.ringPaint.strokeWidth = 1.8f * d
        }

        paints.titlePaint.color = withAlpha(onSurfaceColor, factor)
        val subject = commit.subject.ifEmpty { commit.hash.take(7) }
        canvas.drawText(ellipsize(subject, paints.titlePaint, available), left, midY - rowHeight * 0.07f, paints.titlePaint)

        var refX = left
        val refY = midY + rowHeight * 0.29f
        if (commit.refs.isNotBlank()) {
            val refs = commit.refs.replace("HEAD -> ", "").replace(", ", " · ")
            val refText = ellipsize(refs, paints.refPaint, available * 0.54f)
            val badgeWidth = paints.refPaint.measureText(refText) + 12f * d
            val badgeColor = if (commit.refs.contains("HEAD -> ")) primaryColor else laneColorOf(row)
            paints.rowRect.set(refX, refY + paints.refPaint.ascent() - 2f * d, refX + badgeWidth, refY + paints.refPaint.descent() + 2f * d)
            paints.highlightPaint.color = withAlpha(badgeColor, 0.12f * factor)
            canvas.drawRoundRect(paints.rowRect, 6f * d, 6f * d, paints.highlightPaint)
            paints.refPaint.color = withAlpha(badgeColor, factor)
            canvas.drawText(refText, refX + 6f * d, refY, paints.refPaint)
            refX += badgeWidth + 8f * d
        }
        paints.smallPaint.color = withAlpha(variantColor, factor)
        val detail = "${commit.hash.take(7)} · ${state.timeTextOf(commit.time)}"
        val remain = (available - (refX - left)).coerceAtLeast(30f * d)
        canvas.drawText(ellipsize(detail, paints.smallPaint, remain), refX, refY, paints.smallPaint)
    }
    canvas.restore()

    // 小地图
    if (miniAlpha <= 0.01f || height < 80f * d) return
    val miniWidth = 56f * d
    val miniHeight = (miniWidth * (worldHeight / worldWidth)).coerceIn(52f * d, min(132f * d, height - 28f * d))
    val miniLeft = width - miniWidth - 14f * d
    val miniTop = 14f * d
    paints.miniRect.set(miniLeft, miniTop, miniLeft + miniWidth, miniTop + miniHeight)
    paints.miniFillPaint.color = withAlpha(miniBgColor, 0.94f * miniAlpha)
    canvas.drawRoundRect(paints.miniRect, 10f * d, 10f * d, paints.miniFillPaint)
    paints.miniBorderPaint.strokeWidth = 0.8f * d
    paints.miniBorderPaint.color = withAlpha(outlineColor, miniAlpha)
    canvas.drawRoundRect(paints.miniRect, 10f * d, 10f * d, paints.miniBorderPaint)

    val sx = miniWidth / worldWidth
    val sy = miniHeight / worldHeight
    val dot = paints.miniDotPaint
    val dotRadius = min(1.1f * d, 1.6f)
    // 小地图高度只有一百多 dp，逐条画上千个点既看不出来又每帧都跑（#528）。
    // 按「每个点至少占 1dp」抽样，行数多时跳着画，视觉密度不变。
    val rowPx = rowHeight * sy
    val step = if (rowPx > 0f) maxOf(1, (1f / rowPx).toInt()) else 1
    var row = 0
    while (row < commits.size) {
        val lane = state.laneOf.getOrElse(row) { 0 }
        dot.color = withAlpha(laneColorOf(row), 0.8f * miniAlpha)
        canvas.drawCircle(
            miniLeft + (leftPad + lane * laneWidth + laneWidth / 2f) * sx,
            miniTop + (row * rowHeight + rowHeight / 2f) * sy,
            dotRadius,
            dot,
        )
        row += step
    }

    val selectedRow = state.selected?.let { state.rowOf[it] }
    if (selectedRow != null) {
        val lane = state.laneOf.getOrElse(selectedRow) { 0 }
        dot.color = withAlpha(primaryColor, miniAlpha)
        canvas.drawCircle(
            miniLeft + (leftPad + lane * laneWidth + laneWidth / 2f) * sx,
            miniTop + (selectedRow * rowHeight + rowHeight / 2f) * sy,
            1.8f * d,
            dot,
        )
    }

    // 视口框：当前屏幕在世界坐标里的范围，超出小地图的部分先裁掉再画。
    val viewLeft = -offsetX / scale
    val viewTop = -offsetY / scale
    val viewRight = viewLeft + width / scale
    val viewBottom = viewTop + height / scale
    paints.rowRect.set(
        (miniLeft + viewLeft * sx).coerceIn(miniLeft, miniLeft + miniWidth),
        (miniTop + viewTop * sy).coerceIn(miniTop, miniTop + miniHeight),
        (miniLeft + viewRight * sx).coerceIn(miniLeft, miniLeft + miniWidth),
        (miniTop + viewBottom * sy).coerceIn(miniTop, miniTop + miniHeight),
    )
    if (paints.rowRect.width() > 1f && paints.rowRect.height() > 1f) {
        paints.miniViewPaint.strokeWidth = 1.4f * d
        paints.miniViewPaint.color = withAlpha(primaryColor, miniAlpha)
        canvas.drawRoundRect(paints.rowRect, 3f * d, 3f * d, paints.miniViewPaint)
    }
}

/** 二分找最长可容纳前缀：逐字符递减最坏要 text.length 次 measureText（#529）。 */
private fun ellipsize(
    text: String,
    paint: Paint,
    maxWidth: Float,
): String {
    if (paint.measureText(text) <= maxWidth) return text
    val ellipsis = "…"
    val budget = maxWidth - paint.measureText(ellipsis)
    if (budget <= 0f) return ellipsis
    var lo = 0
    var hi = text.length
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        if (paint.measureText(text, 0, mid) <= budget) lo = mid else hi = mid - 1
    }
    if (lo > 0 && text[lo - 1].isHighSurrogate()) lo--
    return text.substring(0, lo) + ellipsis
}

private fun withAlpha(
    color: Int,
    factor: Float,
): Int {
    val alpha = ((color ushr 24 and 0xFF) * factor).toInt().coerceIn(0, 255)
    return (color and 0x00FFFFFF) or (alpha shl 24)
}
