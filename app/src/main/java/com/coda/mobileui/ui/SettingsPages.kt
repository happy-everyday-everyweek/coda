package com.coda.mobileui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.PaletteStyleLabels
import com.coda.mobileui.bottomSafeInsetPx
import com.coda.mobileui.topSafeInsetPx
import com.coda.palette.PaletteStyle

// 设置二级页与设置弹卡里共用的 Compose 小组件（#1136）。
//
// 这些组件对应 View 时代 SettingsDetailActivity 里反复手搓的
// sheetBodyText / sheetSectionLabel / sheetWideButton / EditText / CheckBox：
// 统一收口后，弹卡内容块只写业务文案与回调，版式与颜色都跟随 MaterialTheme。

/** 弹卡正文（旧 `sheetBodyText`）：13sp、onSurfaceVariant、上下 2dp。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetBody(
    text: String,
    modifier: Modifier = Modifier,
) {
    SettingsSheetText(text = text, modifier = modifier.padding(vertical = 2.dp))
}

/** 弹卡里可定制的文字：颜色 / 字号 / 字重由调用方指定，默认沿用正文口径。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontSize: TextUnit = 13.sp,
    fontWeight: FontWeight? = null,
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        modifier = modifier,
    )
}

/** 弹卡小标题（旧 `sheetSectionLabel`）：13sp 中等字重、上 14dp 下 6dp。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetSection(text: String) {
    SettingsSheetText(
        text = text,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp),
    )
}

/** 弹卡内整行按钮（旧 `sheetWideButton`）；danger 时文字用主题错误色。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetButton(
    label: String,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Text(
            text = label,
            color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
    }
}

/** 弹卡内描边按钮（旧 ASR「保存并测试」的 MaterialButton outlined）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetOutlinedButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Text(label)
    }
}

/**
 * 弹卡内复选行（旧 Material CheckBox + 文案）。
 *
 * 整行可点、最小高 48dp；复选框本身不单独响应，与设置行的开关同一口径。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetCheckbox(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 14.sp,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

/**
 * 弹卡内单选列表项（旧 sheetPickList 的 TextView 行）。
 *
 * 选中项用主题主色，其余用 onSurfaceVariant；上下 14dp、左右 2dp 内距沿用旧版。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetPickRow(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 16.sp,
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 2.dp, vertical = 14.dp),
    )
}

/** 弹卡内错误提示（旧 EditText.error 的替代）：主题错误色 13sp。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetError(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.error,
        fontSize = 13.sp,
        modifier = modifier,
    )
}

/**
 * 弹卡内单行 / 多行输入框（旧 EditText）。
 *
 * [password] 为 true 时用密码样式（敏感配置项）；[keyboardType] 对应旧 inputType
 * （数字 / URI / 普通文本）。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        enabled = enabled,
        placeholder = {
            if (placeholder.isNotEmpty()) {
                Text(text = placeholder)
            }
        },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

/**
 * 主色圆形色块（旧 pickAccent 的 GradientDrawable 圆点）。
 *
 * 48dp 圆点 + 8dp 外边距；选中时描 3dp onSurface 边。点击选色。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsAccentSwatch(
    color: Int,
    selected: Boolean,
    contentDescription: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = CircleShape
    Box(
        modifier =
            modifier
                .padding(8.dp)
                .size(48.dp)
                .clip(shape)
                .background(Color(color))
                .then(
                    if (selected) {
                        Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, shape)
                    } else {
                        Modifier
                    },
                ).clickable(onClick = onClick)
                .semantics { this.contentDescription = contentDescription },
    )
}

/**
 * 配色风格行（旧 pickPaletteStyle 的手拼行）：三段弧预览当前种子色 + 名称 / 说明 + 选中勾。
 *
 * 预览色板由 [rememberSeedPalette] 后台生成，算好前只画占位，算完自动重绘。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsPaletteStyleRow(
    seed: Int,
    style: PaletteStyle,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = rememberSeedPalette(seed = seed, style = style)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PaletteSwatch(palette = palette, modifier = Modifier.size(44.dp))
        Column(modifier = Modifier.padding(start = 14.dp).weight(1f)) {
            Text(
                text = PaletteStyleLabels.name(style),
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 16.sp,
            )
            Text(
                text = PaletteStyleLabels.description(style),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
            )
        }
        Text(
            text = if (selected) "✓" else "",
            color = MaterialTheme.colorScheme.primary,
            fontSize = 18.sp,
            modifier = Modifier.padding(start = 14.dp),
        )
    }
}

/**
 * 页面根节点的系统栏避让（旧 `View.applySystemBarsInset()` 的 Compose 版）。
 *
 * 顶部 / 底部取系统栏与刘海并集；沉浸式下系统栏常报 0，此时按
 * [topSafeInsetPx] / [bottomSafeInsetPx] 的资源高度兜底，与 View 时代同一口径。
 */
@Composable
fun Modifier.codaSystemBarsInset(): Modifier {
    val context = LocalContext.current
    val density = LocalDensity.current
    val insets: PaddingValues =
        WindowInsets.systemBars
            .union(WindowInsets.displayCutout)
            .asPaddingValues()
    val topPx = with(density) { insets.calculateTopPadding().toPx() }
    val bottomPx = with(density) { insets.calculateBottomPadding().toPx() }
    val top = if (topPx > 0f) topPx else context.topSafeInsetPx().toFloat()
    val bottom = if (bottomPx > 0f) bottomPx else context.bottomSafeInsetPx().toFloat()
    return padding(
        top = with(density) { top.toDp() },
        bottom = with(density) { bottom.toDp() },
    )
}
