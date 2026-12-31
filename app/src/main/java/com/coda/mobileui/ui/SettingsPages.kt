package com.coda.mobileui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.coda.mobileui.Motion
import com.coda.mobileui.PaletteStyleLabels
import com.coda.mobileui.R
import com.coda.mobileui.bottomSafeInsetPx
import com.coda.mobileui.topSafeInsetPx
import com.coda.palette.PaletteStyle

// 设置首页、二级页与弹卡里共用的 Compose 小组件（#1136）。
//
// 这些组件对应 View 时代 SettingsDetailActivity 里反复手搓的
// sheetBodyText / sheetSectionLabel / sheetWideButton / EditText / CheckBox：
// 统一收口后，弹卡内容块只写业务文案与回调，版式与颜色都跟随 MaterialTheme。

/** 首页就地筛选，清除和系统返回不触发页面跳转。 */
@Suppress("FunctionName")
@Composable
internal fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    resultCount: Int,
    modifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val hint = stringResource(R.string.settings_category_search)
    BackHandler(enabled = query.isNotEmpty()) {
        focus.clearFocus()
        onQueryChange("")
    }
    Column(modifier) {
        TextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint },
            placeholder = { Text(hint) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            colors =
                TextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerHigh,
                    unfocusedContainerColor = colors.surfaceContainer,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    focusedLeadingIconColor = colors.primary,
                ),
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            trailingIcon = {
                AnimatedVisibility(
                    visible = query.isNotEmpty(),
                    enter = fadeIn(tween(Motion.QUICK.toInt(), easing = MotionM3)),
                    exit = fadeOut(tween(Motion.QUICK.toInt(), easing = MotionM3)),
                ) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(painterResource(R.drawable.ic_close_lucide), stringResource(R.string.settings_category_clear))
                    }
                }
            },
        )
        AnimatedVisibility(
            visible = query.isNotBlank(),
            enter = expandVertically(tween(Motion.QUICK.toInt(), easing = MotionM3), expandFrom = Alignment.Top),
            exit = shrinkVertically(tween(Motion.QUICK.toInt(), easing = MotionM3), shrinkTowards = Alignment.Top),
        ) {
            Text(
                text =
                    if (resultCount == 0) {
                        stringResource(R.string.settings_category_empty)
                    } else {
                        stringResource(R.string.settings_category_results, resultCount)
                    },
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier =
                    Modifier
                        .padding(horizontal = 16.dp)
                        .padding(top = 12.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** 弹卡正文。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetBody(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(vertical = 2.dp),
    )
}

/** 弹卡里可定制的文字：颜色 / 字号 / 字重由调用方指定。 */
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

/** 弹卡小标题与页面分组共用标题层级。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SettingsSheetSection(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp).semantics { heading() },
    )
}

/** 危险操作使用成对的容器和文字色，避免在主色按钮上叠加低对比的红字。 */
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
        modifier = modifier.fillMaxWidth().padding(top = 8.dp),
        colors =
            if (danger) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
            } else {
                ButtonDefaults.buttonColors()
            },
    ) {
        Text(label)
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
        modifier = modifier.fillMaxWidth().padding(top = 8.dp),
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
                .clip(MaterialTheme.shapes.medium)
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
                .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

/** 弹卡单选项与配色预览共享选中反馈，占位固定，打勾不挤动文案。 */
@Suppress("FunctionName")
@Composable
private fun SheetChoice(
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(
        if (selected) colors.secondaryContainer else Color.Transparent,
        animationSpec = tween(Motion.QUICK.toInt(), easing = MotionM3),
        label = "settingsSheetChoice",
    )
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(background)
                .selectable(selected, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { content() }
        Box(Modifier.padding(start = 12.dp).size(24.dp)) {
            if (selected) {
                Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = colors.onSecondaryContainer)
            }
        }
    }
}

@Suppress("FunctionName")
@Composable
fun SettingsSheetPickRow(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    SheetChoice(selected, modifier, onClick) {
        Text(
            text = label,
            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/** 表单错误出现时就地展开，读屏服务可直接获知，无需移走输入框焦点。 */
@Suppress("FunctionName")
@Composable
fun SettingsSheetError(
    text: String,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visibleState = remember { MutableTransitionState(false).apply { targetState = true } },
        enter =
            fadeIn(tween(Motion.QUICK.toInt(), easing = MotionM3)) +
                expandVertically(tween(Motion.STANDARD.toInt(), easing = MotionM3), expandFrom = Alignment.Top),
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.bodyMedium,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.medium)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        error(text)
                    },
        )
    }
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
    allowReveal: Boolean = false,
    errorText: String? = null,
    focusRequest: Int? = null,
) {
    val focus = remember { FocusRequester() }
    val bring = remember { BringIntoViewRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    // 只记在本次组合，不写入 SavedState；换页、失焦、权限弹窗或切到后台都重新遮盖。
    var revealed by remember { mutableStateOf(false) }
    if (password && allowReveal) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer =
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) revealed = false
                }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(windowFocused) { if (!windowFocused) revealed = false }
    }
    LaunchedEffect(focusRequest) {
        if (focusRequest != null && enabled) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    val bottomInset = WindowInsets.ime.union(WindowInsets.systemBars).getBottom(LocalDensity.current)
    LaunchedEffect(focused, focusRequest, bottomInset) {
        if (focused) {
            // 等 supportingText 参与测量，再把整项（含错误）滚入视口。重复提交也要重新定位。
            withFrameNanos { }
            bring.bringIntoView()
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .focusRequester(focus)
                .bringIntoViewRequester(bring)
                .onFocusChanged {
                    focused = it.isFocused
                    if (!focused) revealed = false
                }.semantics {
                    if (password) {
                        password()
                        // 遮盖时，编辑语义和可见字符保持一致。
                        this[SemanticsProperties.EditableText] =
                            AnnotatedString(if (!revealed) "•".repeat(value.length) else value)
                    }
                    if (errorText != null) error(errorText)
                },
        enabled = enabled,
        isError = errorText != null,
        supportingText =
            errorText?.let { message ->
                { Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            },
        shape = MaterialTheme.shapes.medium,
        label =
            if (placeholder.isNotEmpty()) {
                { Text(text = placeholder) }
            } else {
                null
            },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        keyboardOptions =
            if (password) {
                KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
            } else {
                KeyboardOptions(keyboardType = keyboardType)
            },
        visualTransformation = if (password && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon =
            if (password && allowReveal) {
                {
                    val description =
                        stringResource(if (revealed) R.string.settings_hide_secret else R.string.settings_show_secret, placeholder)
                    TextButton(
                        modifier = Modifier.semantics { contentDescription = description },
                        enabled = enabled,
                        onClick = {
                            if (!revealed) focus.requestFocus()
                            revealed = !revealed
                        },
                    ) {
                        Text(stringResource(if (revealed) R.string.settings_hide else R.string.settings_show))
                    }
                }
            } else {
                null
            },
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
    // 黑、白与色块的对比度在相对亮度约 0.179 时相同，取对比度更高的那一个。
    val ink = if (Color(color).luminance() > 0.179f) Color.Black else Color.White
    Box(
        contentAlignment = Alignment.Center,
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
                        Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                    },
                ).selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                .semantics { this.contentDescription = contentDescription },
    ) {
        if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = ink)
    }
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
    SheetChoice(selected, modifier, onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PaletteSwatch(palette = palette, modifier = Modifier.size(44.dp))
            Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                Text(
                    text = PaletteStyleLabels.name(style),
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = PaletteStyleLabels.description(style),
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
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
