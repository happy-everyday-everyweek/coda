package com.coda.mobileui.ui

import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsActionListener
import com.coda.mobileui.SettingsRowHeight

/** 设置行的间距常量：与 values/dimens.xml 的 settings_* 逐项对齐。 */
private object SettingsSpacing {
    /** 卡片左右外边距（settings_card_margin）；宿主未指定水平内距时使用。 */
    val CardMargin: Dp = 16.dp

    /** 卡片圆角（settings_card_corner = corner_card）。 */
    val CardCorner: Dp = 16.dp

    /** 分组内相邻行之间的断开缝（settings_card_gap），颜色与页面背景相同。 */
    val CardGap: Dp = 3.dp

    /** 卡片内文字距卡片边缘的距离（settings_card_text_inset）。 */
    val CardTextInset: Dp = 16.dp

    /** Category 行首图标边长（settings_category_icon）。 */
    val CategoryIcon: Dp = 24.dp

    /** Category 图标与文字列的间隔（settings_category_icon_gap）。 */
    val CategoryIconGap: Dp = 16.dp

    /** 文本列上下留白（view_settings_row.xml 的 paddingTop / paddingBottom）。 */
    val TextVertical: Dp = 12.dp

    /** 副标题与标题之间的间隔（view_settings_row.xml 的 layout_marginTop）。 */
    val TextGap: Dp = 2.dp

    /** 尾部开关 / 单选钮与文字列的间隔（view_settings_row.xml 的 layout_marginStart）。 */
    val TrailingGap: Dp = 16.dp

    /** 分组标题上 / 下留白（view_settings_header.xml 的 MD3 4/8 梯度）。 */
    val HeaderPaddingTop: Dp = 4.dp
    val HeaderPaddingBottom: Dp = 8.dp
}

/**
 * 设置行的 Compose 渲染（#1136）。
 *
 * 版式与 View 时代（SettingsViewBuilder + res/layout/view_settings_*.xml）保持一致：
 * 同一分组共用一张卡片轮廓——组内首行只保留上方 16dp 圆角、末行只保留下方 16dp 圆角，
 * 中间各行是直角；相邻行之间插一条与页面背景同色的 3dp 细缝，使卡片在行与行之间断开。
 * 行最小高按 MD3 ListItem 规范：无副标题 56dp、带副标题 72dp，随 fontScale 放大，
 * 下限 48dp（见 [SettingsRowHeight]）。
 *
 * @param rows 要渲染的设置行。
 * @param listener 行交互回调；null 时所有行不可交互。
 * @param horizontalInset 卡片自身的左右外边距；null 取 settings_card_margin（16dp）。
 *   宿主在 CodaSheet 里传 0dp：sheet 内容区已有 16dp 留白，卡片内文字 = 16dp + 16dp = 32dp。
 * @param onCategoryClick 一级分类入口的点击回调，参数是目标页面 key。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsList(
    rows: List<SettingRow>,
    modifier: Modifier = Modifier,
    listener: SettingsActionListener? = null,
    horizontalInset: Dp? = null,
    onCategoryClick: ((String) -> Unit)? = null,
) {
    // 未知 kind 的 Custom 行不会渲染，但在这之前它已经推进了分组、并被相邻行当成分组边界：
    // 不可见的行会悄悄切断单选互斥与卡片分组，还会多插一条断开缝。
    // 先在入口过滤掉，后续分组 / 边界的计算只看到真正会渲染的行。
    val visibleRows =
        remember(rows) {
            rows.filterNot { row ->
                if (row is SettingRow.Custom && !row.isRenderable()) {
                    Log.w("SettingsList", "unknown custom row kind: ${row.kind}")
                    true
                } else {
                    false
                }
            }
        }
    val cardInset = horizontalInset ?: SettingsSpacing.CardMargin
    val cardColor = MaterialTheme.colorScheme.surfaceContainer
    val pageColor = MaterialTheme.colorScheme.background

    Column(modifier) {
        visibleRows.forEachIndexed { index, row ->
            val prev = visibleRows.getOrNull(index - 1)
            val next = visibleRows.getOrNull(index + 1)
            if (row is SettingRow.Header) {
                // 分组首行决定标题缩进：Category 行带 24dp 图标 + 16dp 间隔，
                // 标题按卡片外距 + 卡片内距 + 图标位对齐到分类文字左缘；
                // 其余行没有图标，按卡片外距 + 卡片内距。
                val firstContent =
                    visibleRows
                        .drop(index + 1)
                        .takeWhile { it !is SettingRow.Header }
                        .firstOrNull()
                val headerInset =
                    cardInset + SettingsSpacing.CardTextInset +
                        if (firstContent is SettingRow.Category) {
                            SettingsSpacing.CategoryIcon + SettingsSpacing.CategoryIconGap
                        } else {
                            0.dp
                        }
                Text(
                    text = row.title,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleSmall,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(
                                start = headerInset,
                                end = headerInset,
                                top = SettingsSpacing.HeaderPaddingTop,
                                bottom = SettingsSpacing.HeaderPaddingBottom,
                            ),
                )
                return@forEachIndexed
            }

            // 自定义视图自带容器样式，不参与分组圆角，前后也不需要组内断开缝。
            // 热力图例外：它已经是标准卡片容器，按普通行参与分组与分隔。
            val isCustom = row is SettingRow.Custom && row.kind != SettingRow.Custom.KIND_HEATMAP
            val isFirstInGroup = prev == null || isGroupBoundary(prev)
            val isLastInGroup = next == null || isGroupBoundary(next)
            if (!isFirstInGroup && !isCustom) {
                // 断开缝与卡片同宽：卡片自身有卡片外距留白，缝也带上同样的外距，
                // 否则缝会比卡片宽出一截，分组之间看起来就是「一条线横穿整屏」。
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = cardInset)
                        .height(SettingsSpacing.CardGap)
                        .background(pageColor),
                )
            }
            val shape = groupShape(isFirst = isFirstInGroup, isLast = isLastInGroup)
            when (row) {
                is SettingRow.Category -> {
                    renderCategoryRow(row, cardInset, shape, cardColor, onCategoryClick)
                }

                is SettingRow.Value -> {
                    renderValueRow(row, cardInset, shape, cardColor, listener)
                }

                is SettingRow.Toggle -> {
                    renderToggleRow(row, cardInset, shape, cardColor, listener)
                }

                is SettingRow.Radio -> {
                    // 单选项点选后的选中态只作用于本视觉分组（同一分组项共用
                    // 以段首为键的 remembered 状态），点一下立即互斥、不等宿主回传；
                    // 宿主重建（rows 变化）后回到 row.checked。
                    val scopeKey = groupScopeKey(visibleRows, index)
                    val picked = remember(visibleRows, scopeKey) { mutableStateOf<String?>(null) }
                    val pickedKey = picked.value
                    val checked =
                        if (pickedKey != null && row.key.isNotEmpty()) {
                            pickedKey == row.key
                        } else {
                            row.checked
                        }
                    renderRadioRow(
                        row = row,
                        checked = checked,
                        cardInset = cardInset,
                        shape = shape,
                        cardColor = cardColor,
                        listener = listener,
                        onPicked = {
                            // 空 key / 无回调继续走宿主的 row.checked，不改本地点选态。
                            if (row.key.isNotEmpty() && listener != null) {
                                picked.value = row.key
                            }
                        },
                    )
                }

                is SettingRow.Custom -> {
                    if (row.kind == SettingRow.Custom.KIND_HEATMAP) {
                        renderHeatmapRow(row, cardInset, shape, cardColor)
                    } else if (row.kind == SettingRow.Custom.KIND_PET_STAGE) {
                        PetStage(pageKey = row.key.ifEmpty { "pet" }, modifier = Modifier.fillMaxWidth())
                    }
                }

                is SettingRow.Header -> {
                    // Header 在上面的分支里提前处理，不会走到这里。
                }
            }
        }
    }
}

/** 该 Custom 行是否会真正渲染；未知 kind 落到不渲染的分支。 */
private fun SettingRow.Custom.isRenderable(): Boolean = kind == SettingRow.Custom.KIND_HEATMAP || kind == SettingRow.Custom.KIND_PET_STAGE

/**
 * 视觉分组边界：Header 与 Custom 行（热力图是标准卡片，不算边界）。
 * 与 View 时代的分组 / 单选互斥边界同一口径。
 */
private fun isGroupBoundary(row: SettingRow): Boolean =
    row is SettingRow.Header ||
        (row is SettingRow.Custom && row.kind != SettingRow.Custom.KIND_HEATMAP)

/**
 * 单选项所在的视觉分组键：分组边界之间的连续段落。
 *
 * 用段首普通行的 key 做键（没有 key 时退回段首下标），同一分组的多个 Radio
 * 得到同一个键，从而共用同一份 remembered 选中态；不同分组互不影响。
 */
private fun groupScopeKey(
    rows: List<SettingRow>,
    index: Int,
): String {
    var start = index
    while (start > 0 && !isGroupBoundary(rows[start - 1])) start--
    val anchor = rows.getOrNull(start) ?: return "g$start"
    val key =
        when (anchor) {
            is SettingRow.Radio -> anchor.key
            is SettingRow.Value -> anchor.key
            is SettingRow.Toggle -> anchor.key
            is SettingRow.Category -> anchor.page
            else -> ""
        }
    return if (key.isNotEmpty()) "k:$key" else "i:$start"
}

/**
 * 分组卡片轮廓：组首只给上圆角、组末只给下圆角，组内其余行是直角。
 * Custom 行自带容器、不渲染卡片，因此不会走到这里。
 */
private fun groupShape(
    isFirst: Boolean,
    isLast: Boolean,
): RoundedCornerShape {
    val corner = SettingsSpacing.CardCorner
    return RoundedCornerShape(
        topStart = if (isFirst) corner else 0.dp,
        topEnd = if (isFirst) corner else 0.dp,
        bottomStart = if (isLast) corner else 0.dp,
        bottomEnd = if (isLast) corner else 0.dp,
    )
}

/**
 * 行最小高：56dp / 72dp 按 fontScale 放大、下限 48dp，
 * 直接复用 [SettingsRowHeight.scaledMinHeightPx]，与 View 时代同一套语义。
 */
@Composable
private fun minRowHeight(hasSecondaryText: Boolean): Dp {
    val density = LocalDensity.current
    val baseDp = if (hasSecondaryText) SettingsRowHeight.TWO_LINE_DP else SettingsRowHeight.SINGLE_LINE_DP
    val basePx = with(density) { baseDp.dp.roundToPx() }
    val floorPx = with(density) { SettingsRowHeight.FLOOR_DP.dp.roundToPx() }
    val scaledPx = SettingsRowHeight.scaledMinHeightPx(basePx, density.fontScale, floorPx)
    return with(density) { scaledPx.toDp() }
}

/** 行内容容器：卡片外距 + 卡片圆角与底色，再套上内容区。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun CardContainer(
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
    clickable: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .padding(horizontal = cardInset)
                .clip(shape)
                .background(cardColor)
                .then(if (clickable) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        content()
    }
}

/** 行内文字列：标题（onSurface）+ 可选副标题（onSurfaceVariant，空串不占位）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun RowTextColumn(
    title: String,
    secondary: String,
    secondaryColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(vertical = SettingsSpacing.TextVertical),
        verticalArrangement = Arrangement.spacedBy(SettingsSpacing.TextGap),
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        // 空副标题不占位：与 View 时代同口径（#1127），否则同组里凭空多出一段间隙。
        if (secondary.isNotEmpty()) {
            Text(
                text = secondary,
                color = secondaryColor,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 分类入口：行首 24dp 图标 + 16dp 间隔 + 标题 / 摘要两行。 */
@Composable
private fun renderCategoryRow(
    row: SettingRow.Category,
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
    onCategoryClick: ((String) -> Unit)?,
) {
    CardContainer(
        cardInset = cardInset,
        shape = shape,
        cardColor = cardColor,
        clickable = true,
        onClick = { onCategoryClick?.invoke(row.page) },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = minRowHeight(hasSecondaryText = row.summary.isNotEmpty()))
                    .padding(horizontal = SettingsSpacing.CardTextInset),
        ) {
            Image(
                painter = painterResource(row.iconRes),
                contentDescription = null,
                modifier = Modifier.size(SettingsSpacing.CategoryIcon),
            )
            Spacer(Modifier.width(SettingsSpacing.CategoryIconGap))
            RowTextColumn(
                title = row.title,
                secondary = row.summary,
                secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 值行：标题 + 值副标题。key 非空且存在回调时才可点。 */
@Composable
private fun renderValueRow(
    row: SettingRow.Value,
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
    listener: SettingsActionListener?,
) {
    val clickable = row.key.isNotEmpty() && listener != null
    CardContainer(
        cardInset = cardInset,
        shape = shape,
        cardColor = cardColor,
        clickable = clickable,
        onClick = { listener?.onValueClick(row.key) },
    ) {
        RowTextColumn(
            title = row.title,
            secondary = row.value,
            secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = minRowHeight(hasSecondaryText = row.value.isNotEmpty()))
                    .padding(horizontal = SettingsSpacing.CardTextInset),
        )
    }
}

/** 开关行：整行可点（开关本身不单独响应）；空 key / 无回调时不可交互。 */
@Composable
private fun renderToggleRow(
    row: SettingRow.Toggle,
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
    listener: SettingsActionListener?,
) {
    val interactive = row.key.isNotEmpty() && listener != null
    CardContainer(
        cardInset = cardInset,
        shape = shape,
        cardColor = cardColor,
        clickable = interactive,
        // 上报值以当前状态取反，宿主连续点击 / 不重建时不会反复上报同一个目标值。
        onClick = { listener?.onToggleChange(row.key, !row.checked) },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = minRowHeight(hasSecondaryText = row.subtitle.isNotEmpty()))
                    .padding(horizontal = SettingsSpacing.CardTextInset),
        ) {
            RowTextColumn(
                title = row.title,
                secondary = row.subtitle,
                secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(SettingsSpacing.TrailingGap))
            // 开关本身不单独响应点击：点开关与点行必须走同一条回调，
            // 否则开关本地翻转了但设置值从未生效。
            Switch(checked = row.checked, onCheckedChange = null)
        }
    }
}

/** 单选项行：整行可点；单选钮本身不单独响应；组内点选立即在视觉上互斥。 */
@Composable
private fun renderRadioRow(
    row: SettingRow.Radio,
    checked: Boolean,
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
    listener: SettingsActionListener?,
    onPicked: () -> Unit,
) {
    val interactive = row.key.isNotEmpty() && listener != null
    CardContainer(
        cardInset = cardInset,
        shape = shape,
        cardColor = cardColor,
        clickable = interactive,
        // 空 key / 无回调是「无动作」行：clickable 为 false，这里不会被执行；
        // 真实回调同时更新本组点选态与宿主。
        onClick = {
            onPicked()
            listener?.onRadioSelect(row.key)
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = minRowHeight(hasSecondaryText = false))
                    .padding(horizontal = SettingsSpacing.CardTextInset),
        ) {
            Text(
                text = row.title,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(SettingsSpacing.TrailingGap))
            RadioButton(selected = checked, onClick = null)
        }
    }
}

/**
 * 热力图行：复用标准设置行卡片，内容区换成 [UsageHeatmap]（横向滚动，宽度随周数变化）。
 * 点格子的当天用量说明由 [UsageHeatmap] 自己画，这里不重复。
 */
@Composable
private fun renderHeatmapRow(
    row: SettingRow.Custom,
    cardInset: Dp,
    shape: RoundedCornerShape,
    cardColor: Color,
) {
    CardContainer(
        cardInset = cardInset,
        shape = shape,
        cardColor = cardColor,
        clickable = false,
        onClick = {},
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SettingsSpacing.CardTextInset, vertical = SettingsSpacing.TextVertical),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
            ) {
                UsageHeatmap(data = row.data)
            }
        }
    }
}
