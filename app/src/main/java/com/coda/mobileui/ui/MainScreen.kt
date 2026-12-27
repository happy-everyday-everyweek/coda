package com.coda.mobileui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.SessionSearchPage
import com.coda.mobileui.SettingsData
import com.kyant.backdrop.backdrops.LayerBackdrop

/**
 * 主界面根（#1136）：内容区换页（会话 / 设置 / 搜索 / Bot）+ 抽屉 + 工作区预览 + 提示条。
 *
 * 大屏（平板 / 折叠屏展开 / 手机横屏）时抽屉常驻，正文让出抽屉宽度，与旧版 DrawerLayout
 * 的大屏行为一致。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainScreen(
    host: MainActivity,
    state: MainUiState,
    backdrop: LayerBackdrop,
) {
    // 返回键：搜索 / Bot / 设置页先收页；抽屉开着时先收抽屉（旧版由 DrawerLayout 处理）
    BackHandler(enabled = state.page != MainPage.CHAT) { host.closeCurrentPage() }
    BackHandler(enabled = state.page == MainPage.CHAT && state.drawerOpen) { host.closeDrawer() }
    // Activity 自己处理 orientation/screenSize 配置变更（manifest configChanges），不会重建，
    // 所以 wide 不能只 remember 一次；跟着 LocalConfiguration 变（OCR low）。
    val configuration = LocalConfiguration.current
    val wide = remember(configuration) { host.isWideLayout() }
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(start = if (wide) 304.dp else 0.dp),
        ) {
            when (state.page) {
                MainPage.CHAT -> MainChatPage(host, state, backdrop)
                MainPage.SETTINGS -> MainSettingsPage(host, state)
                MainPage.SEARCH -> MainSearchPage(host)
                MainPage.BOT -> MainBotPage(host)
            }
        }
        MainDrawer(host, state, wide)
        // 左滑工作区跟手预览（右缘锚定，宽度跟手）
        if (state.workspacePreview > 0f) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(state.workspacePreview.coerceIn(0f, 1f))
                        .background(
                            MaterialTheme.colorScheme.surface,
                            RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                        ),
            )
        }
        // 底部提示：暂缓请求条 + 轻提示
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (state.deferredCount > 0) {
                MainDeferredBar(host, state)
            }
            state.snack?.let { snack ->
                MainSnackbarBar(
                    snack = snack,
                    onAction = {
                        // 走宿主带 token 守卫的关闭：动作回调可能晚于新 snack 到达，
                        // 直接置 null 会把后来的新提示清掉（OCR medium）。
                        host.dismissSnack()
                        snack.action?.invoke()
                    },
                    onDismiss = { host.dismissSnack() },
                )
            }
        }
    }
}

/** 暂缓请求条：队首请求被「稍后处理」后一直可见，点「继续处理」重新弹出该项。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDeferredBar(
    host: MainActivity,
    state: MainUiState,
) {
    Surface(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        tonalElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.deferred_requests_snackbar, state.deferredCount),
                fontSize = 14.sp,
                modifier = Modifier.weight(1f, fill = false),
            )
            TextButton(onClick = { host.continueDeferred() }) {
                Text("继续处理", color = MaterialTheme.colorScheme.inversePrimary)
            }
        }
    }
}

/** 设置页（主区域内换页）：顶栏菜单按钮 + 标题 + 分类列表。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainSettingsPage(
    host: MainActivity,
    state: MainUiState,
) {
    val scheme = MaterialTheme.colorScheme
    val topInsetDp = with(LocalDensity.current) { host.topSafeInset().toDp() }
    val rows = remember(state.revision) { SettingsData.home(host) }
    Column(
        Modifier
            .fillMaxSize()
            .background(scheme.surface),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = topInsetDp + 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { host.openDrawer() }) {
                Icon(
                    painter = painterResource(R.drawable.ic_menu),
                    contentDescription = stringResource(R.string.settings_open_drawer),
                    tint = scheme.onSurface,
                )
            }
            Text(
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineSmall,
                color = scheme.onSurface,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            // 首页只有分类入口（标题 + 摘要）：没有开关/单选项，所以 listener 传 null，
            // 与旧版 SettingsViewBuilder.render(..., onCategoryClick) 不传 listener 一致。
            SettingsList(
                rows = rows,
                listener = null,
                onCategoryClick = { page -> host.openSettingsCategory(page) },
            )
        }
    }
}

/** 会话搜索页（主区域内换页）：包装 [SessionSearchPage]，状态由 Activity 持有。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainSearchPage(host: MainActivity) {
    val searchState = host.ensureSearchState()
    SessionSearchPage(
        state = searchState,
        onClose = { host.hideSearchPage() },
        onPick = { session -> host.openSessionFromSearch(session) },
        modifier = Modifier.fillMaxSize(),
    )
}

/** Coda Bot 页（主区域内换页）：W10 的 Compose 版页面，关闭回到会话页。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainBotPage(host: MainActivity) {
    CodaBotPage(
        host = host,
        onClose = { host.hideBotPage() },
        modifier = Modifier.fillMaxSize(),
    )
}

/** 模型面板（顶栏胶囊下方，非弹窗）：强度卡 / 模型列表两页，点面板外收起。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainModelPanel(
    host: MainActivity,
    state: MainUiState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x33000000))
                .clickable(
                    interactionSource =
                        remember {
                            androidx.compose.foundation.interaction
                                .MutableInteractionSource()
                        },
                    indication = null,
                ) { host.toggleModelPanel() },
        )
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    // 面板空白处也要吃掉点击：否则点到卡片空白处会穿透到下层 scrim，
                    // 被 scrim 的 clickable 当成「点外面」把面板关掉（OCR medium）。
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(horizontal = 12.dp)
                    .padding(top = 6.dp)
                    .align(Alignment.TopCenter),
            shape = RoundedCornerShape(16.dp),
            color = scheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, scheme.outlineVariant),
        ) {
            Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = scheme.surfaceContainerLowest,
                ) {
                    if (state.modelPanelModels) {
                        MainModelListPage(host, state)
                    } else {
                        MainStrengthPage(host, state)
                    }
                }
            }
        }
    }
}

/** 强度页：档位名 + 模型名（点它切到模型页）+ 五档滑杆；Max 档短暂显示提示。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainStrengthPage(
    host: MainActivity,
    state: MainUiState,
) {
    val scheme = MaterialTheme.colorScheme
    // 模型名是普通字段（非 Compose 状态）：随版本号刷新
    val modelPill = remember(state.revision) { host.modelPillLabel }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 136.dp)
            .padding(start = 20.dp, top = 14.dp, end = 20.dp, bottom = 12.dp),
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
            if (state.strengthHint) {
                Text(
                    text = stringResource(R.string.strength_hint),
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.primary,
                )
            } else {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable { host.showModelListPage() }
                            .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = StrengthSliderView.LEVELS[state.strengthLevel.coerceIn(0, StrengthSliderView.LEVELS.lastIndex)],
                        style = MaterialTheme.typography.titleMedium,
                        color = scheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.model_panel_current_model, modelPill),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
        StrengthSlider(
            level = state.strengthLevel,
            onLevelChanged = { host.onStrengthChanged(it) },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(76.dp),
        )
    }
}

/** 模型页：标题（点它回强度页）+ 限高滚动的模型列表 + 「添加供应商」。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainModelListPage(
    host: MainActivity,
    state: MainUiState,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, top = 14.dp, end = 20.dp, bottom = 12.dp),
    ) {
        Text(
            text = stringResource(R.string.model_panel_title),
            style = MaterialTheme.typography.titleSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().clickable { host.showModelStrengthPage() },
        )
        val options = host.zc.modelOptions
        val currentKey = host.zc.currentModel?.let { "${it.first}/${it.second}" }
        val configured = remember(state.modelRevision) { host.modelConfigured() }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 6.dp),
        ) {
            if (options.isEmpty()) {
                Text(
                    text =
                        if (configured) {
                            "供应商已配置，但内核没有返回可用模型。点右上角重试；仍为空就重启核心，并检查端点与密钥是否有效。"
                        } else {
                            "暂无可用模型。请先在 设置 → 模型设置 中添加供应商与模型。"
                        },
                    fontSize = 13.sp,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                )
            } else {
                options.forEach { option ->
                    MainModelOptionRow(
                        name = option.label,
                        provider = option.providerLabel ?: option.providerId,
                        selected = option.key == currentKey,
                        onClick = { host.pickModel(option) },
                    )
                }
            }
            MainModelOptionRow(
                name = stringResource(R.string.model_panel_add_provider_name),
                provider = "",
                selected = false,
                onClick = { host.openProvidersSettings() },
            )
        }
    }
}

/** 模型选项一行：名称 + 供应商（灰色）+ 选中勾。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainModelOptionRow(
    name: String,
    provider: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (provider.isNotBlank()) {
            Text(
                text = provider,
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
        }
        if (selected) {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.padding(start = 12.dp).size(20.dp),
            )
        }
    }
}
