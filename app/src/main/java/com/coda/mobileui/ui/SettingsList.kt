package com.coda.mobileui.ui

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.coda.mobileui.Motion
import com.coda.mobileui.R
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsActionListener
import com.coda.mobileui.SettingsRowHeight
import com.coda.mobileui.SettingsStore
import kotlin.math.roundToInt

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
 * @param listener 值行、开关和单选项的回调；分类入口另走 [onCategoryClick]。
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
    val cardInset = horizontalInset ?: SettingsSpacing.CardMargin
    // 两个首页宿主都只传分类回调；详情页、Sheet 以及借用设置行的页面不要接管返回键或重复进场。
    val home =
        listener == null && onCategoryClick != null && rows.any { it is SettingRow.Category } &&
            rows.all { it is SettingRow.Header || it is SettingRow.Category }
    if (home) {
        val focus = LocalFocusManager.current
        var query by rememberSaveable { mutableStateOf("") }
        val results = remember(rows, query) { filterCategories(rows, query.trim()) }
        val offset = with(LocalDensity.current) { 8.dp.roundToPx() }
        // 首页由主区域直接换入；只在首次进场动一次，输入、滚动和从子页刷新都不重放。
        AnimatedVisibility(
            visibleState = remember { MutableTransitionState(false).apply { targetState = true } },
            enter =
                fadeIn(tween(Motion.QUICK.toInt(), easing = MotionM3)) +
                    slideInVertically(tween(Motion.STANDARD.toInt(), easing = MotionM3)) { offset },
            modifier = modifier,
        ) {
            // 宿主已有 verticalScroll。保持同一个滚动容器，键盘展开时末行也能滚到可见区。
            Column(Modifier.imePadding()) {
                SettingsSearchField(
                    query = query,
                    onQueryChange = { query = it },
                    resultCount = results.count { it is SettingRow.Category },
                    modifier = Modifier.padding(horizontal = cardInset, vertical = 8.dp),
                )
                SettingsGroups(results, cardInset, listener = null) { page ->
                    focus.clearFocus()
                    onCategoryClick(page)
                }
            }
        }
    } else {
        Column(modifier) { SettingsGroups(rows, cardInset, listener, onCategoryClick) }
    }
}

/** 只搜索首页已展示的文字；命中组名时展示整组，否则保留匹配分类及其所属标题。 */
private fun filterCategories(
    rows: List<SettingRow>,
    query: String,
): List<SettingRow> {
    if (query.isEmpty()) return rows
    return buildList {
        var pendingHeader: SettingRow.Header? = null
        var matchesGroup = false
        for (row in rows) {
            when (row) {
                is SettingRow.Header -> {
                    pendingHeader = row
                    matchesGroup = row.title.contains(query, ignoreCase = true)
                }

                is SettingRow.Category -> {
                    if (matchesGroup || row.title.contains(query, ignoreCase = true) || row.summary.contains(query, ignoreCase = true)) {
                        pendingHeader?.let { add(it) }
                        pendingHeader = null
                        add(row)
                    }
                }

                else -> {
                    Unit
                }
            }
        }
    }
}

/** 一次分段，避免每个标题复制后续列表、每个单选项再向前找组首。未知行不能切断同组互斥。 */
private fun settingsGroups(rows: List<SettingRow>): List<List<SettingRow>> =
    buildList {
        var group = mutableListOf<SettingRow>()
        for (row in rows) {
            when {
                row is SettingRow.Header || (row is SettingRow.Custom && row.kind == SettingRow.Custom.KIND_PET_STAGE) -> {
                    if (group.isNotEmpty()) add(group)
                    group = mutableListOf()
                    add(listOf(row))
                }

                row is SettingRow.Custom && row.kind != SettingRow.Custom.KIND_HEATMAP -> {
                    Log.w("SettingsList", "unknown custom row kind: ${row.kind}")
                }

                else -> {
                    group.add(row)
                }
            }
        }
        if (group.isNotEmpty()) add(group)
    }

@Suppress("FunctionName")
@Composable
private fun SettingsGroups(
    rows: List<SettingRow>,
    cardInset: Dp,
    listener: SettingsActionListener?,
    onCategoryClick: ((String) -> Unit)?,
) {
    val groups = remember(rows) { settingsGroups(rows) }
    groups.forEachIndexed { index, group ->
        val row = group.first()
        if (row is SettingRow.Header) {
            val firstContent = groups.getOrNull(index + 1)?.first()
            val headerInset =
                cardInset + SettingsSpacing.CardTextInset +
                    if (firstContent is SettingRow.Category) {
                        SettingsSpacing.CategoryIcon + SettingsSpacing.CategoryIconGap
                    } else {
                        0.dp
                    }
            if (index > 0) Spacer(Modifier.height(12.dp))
            Text(
                text = row.title,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                modifier =
                    Modifier.fillMaxWidth().semantics { heading() }.padding(
                        start = headerInset,
                        end = cardInset + SettingsSpacing.CardTextInset,
                        top = SettingsSpacing.HeaderPaddingTop,
                        bottom = SettingsSpacing.HeaderPaddingBottom,
                    ),
            )
            return@forEachIndexed
        }
        if (row is SettingRow.Custom && row.kind == SettingRow.Custom.KIND_PET_STAGE) {
            PetStage(pageKey = row.key.ifEmpty { "pet" }, modifier = Modifier.fillMaxWidth())
            return@forEachIndexed
        }
        val header = groups.getOrNull(index - 1)?.first() as? SettingRow.Header
        SettingsCardGroup(group, header?.title, cardInset, listener, onCategoryClick)
    }
}

@Suppress("FunctionName")
@Composable
private fun SettingsCardGroup(
    group: List<SettingRow>,
    title: String?,
    cardInset: Dp,
    listener: SettingsActionListener?,
    onCategoryClick: ((String) -> Unit)?,
) {
    // 本地点选态属于这一个视觉分组，宿主回传更新后的行时重新以 checked 为准。
    var pickedKey by remember(group) { mutableStateOf<String?>(null) }
    val onPick: (String) -> Unit = { key ->
        pickedKey = key
        listener?.onRadioSelect(key)
    }
    val card = Modifier.padding(horizontal = cardInset).clip(RoundedCornerShape(SettingsSpacing.CardCorner))
    val levels = remember(group) { blurLevels(group) }
    if (levels != null && title != null) {
        BlurStrengthSlider(levels, title, pickedKey, listener != null, card, onPick)
        return
    }
    // 在整组裁切一次；透明行缝透出实际宿主的底色，Sheet 和页面无需分别猜背景色。
    Column(
        modifier = if (group.all { it is SettingRow.Radio }) card.selectableGroup() else card,
        verticalArrangement = Arrangement.spacedBy(SettingsSpacing.CardGap),
    ) {
        group.forEach { row ->
            when (row) {
                is SettingRow.Category -> {
                    key(row.page) { CategoryRow(row, onCategoryClick) }
                }

                is SettingRow.Value -> {
                    SettingsItem(
                        title = row.title,
                        secondary = row.value,
                        action =
                            if (row.key.isNotEmpty() && listener != null) {
                                Modifier.clickable(role = Role.Button) { listener.onValueClick(row.key) }
                            } else {
                                Modifier
                            },
                    )
                }

                is SettingRow.Toggle -> {
                    ToggleRow(row, listener)
                }

                is SettingRow.Radio -> {
                    RadioRow(
                        row = row,
                        selected = if (pickedKey != null && row.key.isNotEmpty()) pickedKey == row.key else row.checked,
                        enabled = listener != null && row.key.isNotEmpty(),
                        onPick = onPick,
                    )
                }

                is SettingRow.Custom -> {
                    // UsageHeatmap 自行横向滚动，不能再套 horizontalScroll。
                    UsageHeatmap(
                        data = row.data,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = SettingsSpacing.CardTextInset, vertical = SettingsSpacing.TextVertical),
                    )
                }

                is SettingRow.Header -> {
                    Unit
                }
            }
        }
    }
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

/** 所有标准行共享内距与触控高度；动作只绑在整行，尾部控件仅负责绘制。 */
@Suppress("FunctionName")
@Composable
private fun SettingsItem(
    title: String,
    secondary: String = "",
    action: Modifier,
    color: Color = MaterialTheme.colorScheme.surfaceContainer,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    icon: Int? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(color)
                .then(action)
                .heightIn(min = minRowHeight(secondary.isNotEmpty()))
                .padding(horizontal = SettingsSpacing.CardTextInset, vertical = SettingsSpacing.TextVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(SettingsSpacing.CategoryIcon),
            )
            Spacer(Modifier.width(SettingsSpacing.CategoryIconGap))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(SettingsSpacing.TextGap),
        ) {
            Text(
                text = title,
                color = titleColor,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (secondary.isNotEmpty()) {
                Text(
                    text = secondary,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(SettingsSpacing.TrailingGap))
            trailing()
        }
    }
}

@Suppress("FunctionName")
@Composable
private fun CategoryRow(
    row: SettingRow.Category,
    onCategoryClick: ((String) -> Unit)?,
) {
    val interactive = row.page.isNotEmpty() && onCategoryClick != null
    SettingsItem(
        title = row.title,
        secondary = row.summary,
        icon = row.iconRes,
        action =
            if (interactive) {
                Modifier.clickable(role = Role.Button) { onCategoryClick(row.page) }
            } else {
                Modifier
            },
    ) {
        if (interactive) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp).scale(if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f, 1f),
            )
        }
    }
}

@Suppress("FunctionName")
@Composable
private fun ToggleRow(
    row: SettingRow.Toggle,
    listener: SettingsActionListener?,
) {
    val interactive = row.key.isNotEmpty() && listener != null
    SettingsItem(
        title = row.title,
        secondary = row.subtitle,
        action =
            if (interactive) {
                Modifier.toggleable(value = row.checked, role = Role.Switch) { checked ->
                    listener.onToggleChange(row.key, checked)
                }
            } else {
                Modifier.semantics(mergeDescendants = true) {
                    disabled()
                    role = Role.Switch
                    toggleableState = ToggleableState(row.checked)
                }
            },
    ) {
        Switch(
            checked = row.checked,
            onCheckedChange = null,
            enabled = interactive,
            thumbContent =
                if (row.checked) {
                    { Icon(painterResource(R.drawable.ic_check), contentDescription = null, modifier = Modifier.size(16.dp)) }
                } else {
                    null
                },
        )
    }
}

@Suppress("FunctionName")
@Composable
private fun RadioRow(
    row: SettingRow.Radio,
    selected: Boolean,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(
        targetValue = if (selected) colors.secondaryContainer else colors.surfaceContainer,
        animationSpec = tween(Motion.QUICK.toInt(), easing = MotionM3),
        label = "settingsRadio",
    )
    SettingsItem(
        title = row.title,
        color = background,
        titleColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
        action =
            if (enabled) {
                Modifier.selectable(selected = selected, role = Role.RadioButton) { onPick(row.key) }
            } else {
                Modifier.semantics(mergeDescendants = true) {
                    disabled()
                    role = Role.RadioButton
                    this.selected = selected
                }
            },
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
    }
}

/** 只有完整、有明确当前值的强度组可折叠为离散滑块，其他单选组一律原样展示。 */
private fun blurLevels(group: List<SettingRow>): List<SettingRow.Radio>? {
    if (group.size != SettingsStore.BLUR_STRENGTH_NAMES.size) return null
    val levels =
        group.mapIndexed { index, row ->
            if (row !is SettingRow.Radio || row.key != "${SettingsStore.KEY_BLUR_STRENGTH}=$index") return null
            row
        }
    return levels.takeIf { rows -> rows.count { it.checked } == 1 }
}

@Suppress("FunctionName")
@Composable
private fun BlurStrengthSlider(
    levels: List<SettingRow.Radio>,
    title: String,
    pickedKey: String?,
    enabled: Boolean,
    modifier: Modifier,
    onPick: (String) -> Unit,
) {
    val selected = levels.indexOfFirst { if (pickedKey == null) it.checked else it.key == pickedKey }
    var preview by remember(levels, pickedKey) { mutableStateOf<Int?>(null) }
    val active = preview ?: selected
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.background(colors.surfaceContainer).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 拖动只预览档名，松手才沿原单选回调提交一次，避免拖过中间档时反复写入和重绘。
        Slider(
            value = active.toFloat(),
            onValueChange = { preview = it.roundToInt() },
            onValueChangeFinished = {
                val target = preview
                preview = null
                if (target != null && target != selected) onPick(levels[target].key)
            },
            enabled = enabled,
            valueRange = 0f..levels.lastIndex.toFloat(),
            steps = levels.size - 2,
            modifier =
                Modifier.fillMaxWidth(levels.lastIndex.toFloat() / levels.size).semantics {
                    contentDescription = title
                    stateDescription = levels[active].title
                },
        )
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            levels.forEachIndexed { index, level ->
                Text(
                    text = level.title,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    color = if (active == index) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    modifier =
                        Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.medium)
                            .background(if (active == index) colors.secondaryContainer else Color.Transparent)
                            .selectable(selected = active == index, enabled = enabled, role = Role.RadioButton) {
                                onPick(level.key)
                            }.heightIn(min = 48.dp)
                            .padding(vertical = 14.dp),
                )
            }
        }
    }
}
