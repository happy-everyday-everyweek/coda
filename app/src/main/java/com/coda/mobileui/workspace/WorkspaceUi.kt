package com.coda.mobileui.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.SettingsStore

/** 工作区分组卡片的圆角，与设置页 settings_card_corner 一致。 */
internal val WsCardCorner = 16.dp

/** 工作区卡片自身的左右外边距，与设置页 settings_card_margin 一致。 */
internal val WsCardMargin = 16.dp

/** 操作区里的一项：图标、文字与点击动作（与旧 WorkspacePage.Action 同义）。 */
internal data class WsAction(
    val iconRes: Int,
    val label: String,
    val click: () -> Unit,
)

/** 卡片里的一行：可选图标、标题、副标题、尾部文字与点击/长按。 */
internal data class WsRow(
    val iconRes: Int?,
    val title: String,
    val subtitle: String? = null,
    val trailing: String? = null,
    val minHeightDp: Int = 48,
    val verticalPadDp: Float = 10f,
    val titleSp: Float = 15f,
    val subtitleSp: Float = 12f,
    val trailingSp: Float = 12f,
    val longClick: (() -> Unit)? = null,
    val click: (() -> Unit)? = null,
)

/** 卡片外壳：底色 surfaceContainerLow、圆角与设置页一致、零描边零阴影。 */
@Composable
@Suppress("FunctionName")
internal fun WsCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(WsCardCorner),
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = color) {
        Column(content = content)
    }
}

/** 分组标题，对齐设置页：48dp 高、水平 16dp、主题色加粗。 */
@Composable
@Suppress("FunctionName")
internal fun WsSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = WsCardMargin),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.primary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** 分组卡片：组首只保留上圆角、组末只保留下圆角，相邻行之间插一条与页面背景同色的细缝。 */
@Composable
@Suppress("FunctionName")
internal fun WsCardGroup(
    rows: List<WsRow>,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        rows.forEachIndexed { index, row ->
            val first = index == 0
            val last = index == rows.lastIndex
            val shape =
                RoundedCornerShape(
                    topStart = if (first) WsCardCorner else 0.dp,
                    topEnd = if (first) WsCardCorner else 0.dp,
                    bottomStart = if (last) WsCardCorner else 0.dp,
                    bottomEnd = if (last) WsCardCorner else 0.dp,
                )
            WsCard(modifier = Modifier.padding(horizontal = WsCardMargin), shape = shape) {
                WsRowView(row)
            }
            if (!last) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(MaterialTheme.colorScheme.surface),
                )
            }
        }
    }
}

/** 卡片里的一行（内部实现）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
@Suppress("FunctionName")
internal fun WsRowView(
    row: WsRow,
    modifier: Modifier = Modifier,
) {
    val base = modifier.fillMaxWidth().defaultMinSize(minHeight = row.minHeightDp.dp)
    val interactive =
        when {
            row.longClick != null && row.click != null -> {
                base.combinedClickable(
                    onClick = { row.click.invoke() },
                    onLongClick = row.longClick,
                )
            }

            // 只有长按的行不能挂 combinedClickable：空 onClick 会让读屏把它念成「可点按」，
            // 点下去却没反应（旧 buildRow 对这类行明确 isClickable=false，OCR low）。
            row.longClick != null -> {
                val onLong = row.longClick
                base.pointerInput(onLong) {
                    detectTapGestures(onLongPress = { onLong.invoke() })
                }
            }

            row.click != null -> {
                base.clickable { row.click.invoke() }
            }

            else -> {
                base
            }
        }
    Row(
        modifier = interactive.padding(horizontal = 16.dp, vertical = row.verticalPadDp.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.iconRes != null) {
            Icon(
                painter = painterResource(row.iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = row.title,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = row.titleSp.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!row.subtitle.isNullOrEmpty()) {
                Text(
                    text = row.subtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = row.subtitleSp.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (!row.trailing.isNullOrEmpty()) {
            Text(
                text = row.trailing,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = row.trailingSp.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** 信息卡：标题 + 若干行说明，整张可点。 */
@Composable
@Suppress("FunctionName")
internal fun WsInfoCard(
    iconRes: Int?,
    title: String,
    lines: List<String>,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(WsCardCorner)
    val clickable =
        if (onClick != null) {
            modifier
                .padding(horizontal = WsCardMargin)
                .clip(shape)
                .clickable { onClick() }
        } else {
            modifier.padding(horizontal = WsCardMargin)
        }
    Surface(
        modifier = clickable.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 72.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (iconRes != null) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                }
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            lines.forEach { line ->
                Text(
                    text = line,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
    }
}

/** 分组内的空态/提示文字：与卡片同一档留白。 */
@Composable
@Suppress("FunctionName")
internal fun WsHint(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        modifier = modifier.fillMaxWidth().padding(start = 32.dp, top = 2.dp, end = 16.dp, bottom = 10.dp),
    )
}

/** 操作区：并列的描边按钮；宽度不足时自动改成一列（#1005）。 */
@Composable
@Suppress("FunctionName")
internal fun WsActionArea(
    actions: List<WsAction>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(start = WsCardMargin, end = WsCardMargin, top = 12.dp, bottom = 4.dp),
    ) {
        val stackBelowPx = with(LocalDensity.current) { 300.dp.roundToPx() }
        val stack = actionAreaStacks(constraints.maxWidth, stackBelowPx)
        if (stack) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { action ->
                    WsActionButton(action, Modifier.fillMaxWidth())
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { action ->
                    WsActionButton(action, Modifier.weight(1f))
                }
            }
        }
    }
}

/** 操作区里的一个描边按钮。 */
@Composable
@Suppress("FunctionName")
internal fun WsActionButton(
    action: WsAction,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier =
            modifier
                .defaultMinSize(minHeight = 44.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .clickable { action.click() }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(action.iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = action.label,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 卡片（半屏）里的一行菜单项：图标 + 标题 + 副标题。 */
@Composable
@Suppress("FunctionName")
internal fun WsSheetRow(
    iconRes: Int?,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    text = subtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/** 圆角胶囊按钮（Git 控制卡与编辑器头部）。 */
@Composable
@Suppress("FunctionName")
internal fun WsPillButton(
    text: String,
    filled: Boolean,
    fontSize: Float,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(21.dp)
    val scheme = MaterialTheme.colorScheme
    val base =
        if (filled) {
            modifier.clip(shape).background(scheme.primary)
        } else {
            modifier
                .clip(shape)
                .border(1.dp, scheme.onSurface.copy(alpha = 0.25f), shape)
        }
    Box(
        modifier = base.clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (filled) scheme.onPrimary else scheme.onSurface,
            fontSize = fontSize.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 当前代码主题对应的配色。
 *
 * 与旧 FilesPage.palette() 同一套：0 用主题色（跟随深浅与主色），其余四套是固定色板，
 * 按当前深浅模式各取一套。颜色在 Compose 侧取色，避免再解析 XML 主题属性。
 */
@Composable
internal fun rememberCodePalette(): CodePalette {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val store = remember(context) { SettingsStore.get(context) }
    val dark = isSystemInDarkTheme()
    val index = if (dark) store.codeThemeDarkIndex else store.codeThemeLightIndex
    return remember(index, dark, scheme) {
        val comment = scheme.onSurfaceVariant.toArgb()
        val keyword = scheme.primary.toArgb()
        val type = scheme.tertiary.toArgb()
        val string = scheme.secondary.toArgb()
        val number = scheme.onSurface.toArgb()
        val function = scheme.onSurface.toArgb()
        when (index) {
            // GitHub
            1 -> {
                if (dark) {
                    CodePalette(
                        0xFF8B949E.toInt(),
                        0xFFFF7B72.toInt(),
                        0xFFFFA657.toInt(),
                        0xFFA5D6FF.toInt(),
                        0xFF79C0FF.toInt(),
                        0xFFD2A8FF.toInt(),
                    )
                } else {
                    CodePalette(
                        0xFF6A737D.toInt(),
                        0xFFD73A49.toInt(),
                        0xFF6F42C1.toInt(),
                        0xFF032F62.toInt(),
                        0xFF005CC5.toInt(),
                        0xFF6F42C1.toInt(),
                    )
                }
            }

            // Monokai
            2 -> {
                CodePalette(
                    0xFF75715E.toInt(),
                    0xFFF92672.toInt(),
                    0xFF66D9EF.toInt(),
                    0xFFE6DB74.toInt(),
                    0xFFAE81FF.toInt(),
                    0xFFA6E22E.toInt(),
                )
            }

            // Solarized
            3 -> {
                CodePalette(
                    if (dark) 0xFF586E75.toInt() else 0xFF93A1A1.toInt(),
                    0xFF859900.toInt(),
                    0xFFB58900.toInt(),
                    0xFF2AA198.toInt(),
                    0xFFD33682.toInt(),
                    0xFF268BD2.toInt(),
                )
            }

            // One Dark
            4 -> {
                CodePalette(
                    0xFF5C6370.toInt(),
                    0xFFC678DD.toInt(),
                    0xFFE5C07B.toInt(),
                    0xFF98C379.toInt(),
                    0xFFD19A66.toInt(),
                    0xFF61AFEF.toInt(),
                )
            }

            else -> {
                CodePalette(comment, keyword, type, string, number, function)
            }
        }
    }
}
