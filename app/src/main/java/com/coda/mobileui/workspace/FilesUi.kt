package com.coda.mobileui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.R
import com.coda.mobileui.ui.MotionM3

/** 与水波纹共用 InteractionSource；滚动接管、手势取消时一同回弹，不另行拦截触摸。 */
@Composable
private fun Modifier.filesPress(interaction: MutableInteractionSource): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = tween(if (pressed) Motion.TAP_MS.toInt() else Motion.SETTLE_MS.toInt(), easing = MotionM3),
        label = "files-press",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/** 手指拖动时加深，惯性滚动时淡化，停下后退场。只在绘制阶段读位置。 */
@Composable
internal fun Modifier.filesScrollIndicator(state: LazyListState): Modifier {
    val dragged by state.interactionSource.collectIsDraggedAsState()
    val scrolling = state.isScrollInProgress
    val opacity by animateFloatAsState(
        targetValue =
            when {
                dragged -> 0.86f
                scrolling -> 0.46f
                else -> 0f
            },
        animationSpec = tween(if (scrolling) Motion.TAP_MS.toInt() else Motion.PANEL_MS.toInt(), easing = MotionM3),
        label = "files-scroll",
    )
    val color = MaterialTheme.colorScheme.primary
    return drawWithContent {
        drawContent()
        if (opacity <= 0f) return@drawWithContent
        val indicator = state.scrollIndicatorState ?: return@drawWithContent
        val viewport = indicator.viewportSize
        val content = indicator.contentSize
        if (viewport <= 0 || content <= viewport || size.height <= 0f) return@drawWithContent
        val progress = (indicator.scrollOffset.toFloat() / (content - viewport)).coerceIn(0f, 1f)
        val height = (size.height * viewport / content).coerceIn(24.dp.toPx().coerceAtMost(size.height), size.height)
        val width = 3.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) size.width - 5.dp.toPx() else 2.dp.toPx()
        drawRoundRect(
            color = color.copy(alpha = opacity),
            topLeft = Offset(x, (size.height - height) * progress),
            size = Size(width, height),
            cornerRadius = CornerRadius(width / 2),
        )
    }
}

@Composable
@Suppress("FunctionName")
internal fun FilesActionArea(actions: List<WsAction>) {
    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = WsCardMargin, end = WsCardMargin, top = 12.dp, bottom = 4.dp),
    ) {
        val stackBelowPx = with(LocalDensity.current) { 300.dp.roundToPx() }
        if (actionAreaStacks(constraints.maxWidth, stackBelowPx)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { action ->
                    FilesActionButton(action, Modifier.fillMaxWidth())
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { action ->
                    FilesActionButton(action, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
@Suppress("FunctionName")
private fun FilesActionButton(
    action: WsAction,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = action.click,
        interactionSource = interaction,
        modifier = modifier.defaultMinSize(minHeight = 48.dp).filesPress(interaction),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
    ) {
        Icon(
            painter = painterResource(action.iconRes),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = action.label,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
    }
}

/** 目录、文件和压缩包共用一套行样式；窄栏用前置勾选标记，避免尾部文字挤掉文件名。 */
@Composable
@Suppress("FunctionName")
internal fun FilesCardRow(
    row: WsRow,
    first: Boolean,
    last: Boolean,
    selected: Boolean = false,
    selectOnClick: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val shape =
        RoundedCornerShape(
            topStart = if (first) WsCardCorner else 4.dp,
            topEnd = if (first) WsCardCorner else 4.dp,
            bottomStart = if (last) WsCardCorner else 4.dp,
            bottomEnd = if (last) WsCardCorner else 4.dp,
        )
    val color by animateColorAsState(
        if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow,
        animationSpec = tween(Motion.SETTLE_MS.toInt(), easing = MotionM3),
        label = "files-row-selection",
    )
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WsCardMargin)
                .padding(bottom = if (last) 0.dp else 3.dp)
                .defaultMinSize(minHeight = row.minHeightDp.dp)
                .filesPress(interaction)
                .clip(shape)
                .background(color)
                .semantics { if (selected || selectOnClick) this.selected = selected }
                .combinedClickable(
                    interactionSource = interaction,
                    onClickLabel =
                        when {
                            selectOnClick -> "选中文件"
                            row.iconRes == R.drawable.ic_arrow_up -> "返回上一级"
                            else -> "打开"
                        },
                    onLongClickLabel = if (row.longClick != null) "显示文件操作" else null,
                    onLongClick = row.longClick,
                    onClick = requireNotNull(row.click),
                ).padding(horizontal = 12.dp, vertical = row.verticalPadDp.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = if (selected) R.drawable.ic_check else row.iconRes
        if (icon != null) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint =
                    when {
                        selected -> scheme.onSecondaryContainer
                        icon == R.drawable.ic_folder -> scheme.primary
                        icon == R.drawable.ic_archive -> scheme.tertiary
                        else -> scheme.onSurfaceVariant
                    },
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = row.title,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurface,
                fontSize = row.titleSp.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            row.subtitle?.let {
                Text(
                    text = it,
                    color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                    fontSize = row.subtitleSp.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
@Suppress("FunctionName")
internal fun FilesSelectionHint(name: String?) {
    val scheme = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = name != null,
        enter = fadeIn(tween(Motion.SETTLE_MS.toInt())) + expandVertically(tween(Motion.PANEL_MS.toInt(), easing = MotionM3)),
        exit = fadeOut(tween(Motion.TAP_MS.toInt())) + shrinkVertically(tween(Motion.SETTLE_MS.toInt(), easing = MotionM3)),
    ) {
        Text(
            text = "已选：${name.orEmpty()}",
            color = scheme.onSecondaryContainer,
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier
                    .padding(horizontal = WsCardMargin, vertical = 4.dp)
                    .fillMaxWidth()
                    .background(scheme.secondaryContainer, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
@Suppress("FunctionName")
internal fun FilesLoadingState(label: String) {
    val scheme = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "files-loading")
    val opacity by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.66f,
        animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse),
        label = "files-loading-alpha",
    )
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = label,
            color = scheme.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 4.dp).progressSemantics(),
        )
        repeat(3) { index ->
            WsCard(modifier = Modifier.padding(horizontal = WsCardMargin)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 68.dp)
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                        .graphicsLayer { alpha = opacity },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val placeholder = scheme.surfaceContainerHighest
                    Box(Modifier.size(20.dp).background(placeholder, RoundedCornerShape(6.dp)))
                    Spacer(Modifier.width(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(Modifier.fillMaxWidth(if (index == 1) 0.56f else 0.72f).height(12.dp).background(placeholder, CircleShape))
                        Box(Modifier.fillMaxWidth(0.38f).height(9.dp).background(placeholder, CircleShape))
                    }
                }
            }
        }
    }
}

/** 空态与错误共用竖排，双栏手机也给重试按钮和说明留出完整宽度。 */
@Composable
@Suppress("FunctionName")
internal fun FilesStatusCard(
    iconRes: Int,
    title: String,
    subtitle: String,
    onRetry: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val error = onRetry != null
    WsCard(
        modifier = Modifier.padding(horizontal = WsCardMargin, vertical = 4.dp),
        color = if (error) scheme.errorContainer else scheme.surfaceContainerLow,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 16.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (error) scheme.onErrorContainer else scheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = title,
                color = if (error) scheme.onErrorContainer else scheme.onSurface,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = subtitle,
                color = if (error) scheme.onErrorContainer else scheme.onSurfaceVariant,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (onRetry != null) {
                TextButton(onClick = onRetry) {
                    Text("重试", color = scheme.onErrorContainer)
                }
            }
        }
    }
}

@Composable
@Suppress("FunctionName")
internal fun FilesSheetRow(
    iconRes: Int,
    title: String,
    subtitle: String? = null,
    current: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val foreground =
        when {
            destructive -> scheme.error
            current -> scheme.onSecondaryContainer
            else -> scheme.onSurface
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .filesPress(interaction)
                .clip(RoundedCornerShape(12.dp))
                .background(if (current) scheme.secondaryContainer else Color.Transparent)
                .clickable(interactionSource = interaction, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(iconRes), contentDescription = null, tint = foreground, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = foreground, fontSize = 15.sp)
            if (subtitle != null) {
                Text(subtitle, color = if (current) foreground else scheme.onSurfaceVariant, fontSize = 12.sp)
            }
        }
    }
}

/**
 * 编辑器的逻辑行索引。按 UTF-16 偏移、仅在 LF 之后换行，与 TextRange / 转到行一致。
 * gap 前存绝对行首，gap 后存相对文末的行首；一次编辑不必重写后续数万行的偏移。
 * 只在载入时遍历全文；缩进直方图仅维护受影响的逻辑行，纯文本不维护。
 */
internal class EditorLineIndex(
    text: CharSequence,
    trackIndent: Boolean = false,
) {
    private var starts = IntArray(32)
    private var gapStart = 1 // 空文本也有第一行
    private var gapEnd = starts.size
    private var content: CharSequence = ""
    private val indents = if (trackIndent) java.util.TreeMap<Int, Int>() else null

    val totalLines: Int get() = starts.size - gapEnd + gapStart
    val maxIndent: Int get() = indents?.lastEntry()?.key ?: 0

    init {
        update(0, 0, text)
    }

    private fun offset(index: Int): Int = if (index < gapStart) starts[index] else starts[gapEnd + (index - gapStart)] + content.length

    fun startOf(line: Int): Int = offset(line.coerceIn(1, totalLines) - 1)

    private fun lineAt(pos: Int): Int {
        var low = 0
        var high = totalLines
        while (low + 1 < high) {
            val mid = (low + high) ushr 1
            if (offset(mid) <= pos) low = mid else high = mid
        }
        return low
    }

    fun position(caret: Int): CaretPosition {
        val pos = caret.coerceIn(0, content.length)
        val index = lineAt(pos)
        return CaretPosition(index + 1, pos - offset(index) + 1, totalLines)
    }

    /** [start, oldEnd) 是旧版被替换的区间；[text] 是完整的新版正文。 */
    fun update(
        start: Int,
        oldEnd: Int,
        text: CharSequence,
    ) {
        val newEnd = oldEnd + text.length - content.length
        val first = lineAt(start)
        val last = lineAt(oldEnd)
        if (indents != null) for (line in first..last) recordIndent(offset(line), -1)
        while (gapStart > first + 1) starts[--gapEnd] = starts[--gapStart] - content.length
        while (gapStart < first + 1) starts[gapStart++] = starts[gapEnd++] + content.length
        gapEnd += last - first
        content = text
        for (i in start until newEnd) {
            if (text[i] != '\n') continue
            if (gapStart == gapEnd) {
                val length = starts.size
                starts = starts.copyOf(length * 2)
                starts.copyInto(starts, gapEnd + length, gapEnd, length)
                gapEnd += length
            }
            starts[gapStart++] = i + 1
        }
        if (indents != null) for (line in first until gapStart) recordIndent(offset(line), 1)
    }

    private fun recordIndent(
        start: Int,
        delta: Int,
    ) {
        val counts = indents ?: return
        var spaces = 0
        for (i in start until content.length) {
            when (content[i]) {
                ' ' -> {
                    spaces++
                }

                '\t' -> {
                    spaces += 4
                }

                '\r', '\n' -> {
                    return
                }

                else -> {
                    if (spaces == 0) return
                    val count = (counts[spaces] ?: 0) + delta
                    if (count == 0) counts.remove(spaces) else counts[spaces] = count
                    return
                }
            }
        }
    }

    /** 仅查视口内的视觉行。折行续行没有对应逻辑行首，不画号。 */
    fun forEachVisibleNumber(
        first: Int,
        last: Int,
        lineStart: (Int) -> Int,
        draw: (Int, Int) -> Unit,
    ) {
        for (visual in first..last) {
            val start = lineStart(visual)
            val index = lineAt(start)
            if (offset(index) == start) draw(visual, index + 1)
        }
    }
}
