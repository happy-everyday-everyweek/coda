package com.coda.mobileui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.ComposerDraft
import com.coda.mobileui.ComposerState
import com.coda.mobileui.DrawerConversation

/** 主界面内容区当前停在哪一页（#1136）。 */
enum class MainPage { CHAT, SETTINGS, SEARCH, BOT }

internal enum class MainSendAction(
    val enabled: Boolean = false,
) {
    Disabled,
    Importing,
    Sending,
    Send(true),
    Stop(true),
}

internal data class SendRuntime(
    val sessionId: String?,
    val readOnly: Boolean,
    val running: Boolean,
)

/** 保存按下时的意图。不能把发送改成停止、把默认模式改成 Yolo 或发送后续编辑。 */
internal data class MainSendIntent(
    val draft: ComposerDraft,
    val version: Long,
    val runtime: SendRuntime,
    val action: MainSendAction,
    val mode: String,
)

/** 一次轻提示（Snackbar 的 Compose 等价物）。token 区分同文本的连续提示。 */
data class MainSnack(
    val text: String,
    val token: Long,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null,
)

/**
 * 主界面的 Compose 状态。
 *
 * 所有会改变界面的量都放这里：MainActivity 写、Composable 读。控制器（ZController）的
 * 数据不在状态里，而是由 [revision] / [streamRevision] 两个版本号驱动重读——
 * 控制器状态变化时 Activity 自增 [revision]，聊天流里每来一段增量自增 [streamRevision]。
 */
class MainUiState internal constructor(
    private val composer: ComposerState = ComposerState(),
) {
    /** 内容区当前页面（会话 / 设置 / 搜索 / Bot，同级换页）。 */
    var page by mutableStateOf(MainPage.CHAT)

    /** 会话页是否显示聊天流；false 时留空，输入区仍可用。 */
    var chatVisible by mutableStateOf(false)

    /** 控制器/会话快照版本号。 */
    var revision by mutableIntStateOf(0)

    /** 流式文本版本号：只让聊天流重读 liveText / liveReasoning。 */
    var streamRevision by mutableIntStateOf(0)

    /** 演示会话（onRestoreInstanceState 恢复旧草稿 id 时使用）。 */
    var demoConversation by mutableStateOf<DrawerConversation?>(null)

    /** 文本、工作区、发送和附件共用一个所有者，切换会话时整份替换。 */
    internal var composerDraft by composer.current

    internal val canAttachFiles: Boolean get() = composer.pickerOwner == null && !composerDraft.isImporting

    var input: String
        get() = composerDraft.text
        set(value) {
            composerDraft.text = value
        }

    /** 回填斜杠命令或恢复草稿时自增，普通输入不抢光标。 */
    var inputSelectionEndTick by mutableIntStateOf(0)

    /** 输入框是否渲染 Markdown 预览（设置项 inputMarkdownPreview）。 */
    var inputRenderEnabled by mutableStateOf(true)

    /** 新会话要用的工作区路径；null 表示还没选。 */
    var composerWorkspace: String?
        get() = composerDraft.workspace
        set(value) {
            composerDraft.workspace = value
        }

    /** 已绑定的草稿即使尚未载入聊天流，也不能在顶栏换工作区。 */
    internal val canPickWorkspace: Boolean get() = !chatVisible && composerDraft.pendingNewSession

    /** 半屏抽屉是否展开。 */
    var drawerOpen by mutableStateOf(false)

    /** 抽屉是否处于全屏态（右滑展开后变成整屏）。 */
    var fullDrawer by mutableStateOf(false)

    /** 模型面板是否打开（顶栏胶囊下方，非弹窗）。 */
    var modelPanelOpen by mutableStateOf(false)

    /** 模型面板当前显示模型页（false = 思考强度页）。 */
    var modelPanelModels by mutableStateOf(false)

    /** 模型清单/当前模型版本号：面板内列表刷新用。 */
    var modelRevision by mutableIntStateOf(0)

    /** 当前思考强度档位（0=轻度 … 4=Max）。 */
    var strengthLevel by mutableIntStateOf(0)

    /** Max 档短暂显示「更快消耗使用额度」提示。 */
    var strengthHint by mutableStateOf(false)

    /** 顶栏胶囊文案（模型名 / 待确认请求数 / 默认模型）。 */
    var headerPill by mutableStateOf("")

    internal var sendRuntime by mutableStateOf(SendRuntime(null, readOnly = false, running = false))

    internal val sendAction: MainSendAction
        get() {
            val draft = composerDraft
            val runtime = sendRuntime
            val send = if (draft.omittedAttachmentCount > 0) MainSendAction.Disabled else MainSendAction.Send
            return when {
                draft.isSending -> MainSendAction.Sending
                draft.isImporting -> MainSendAction.Importing
                runtime.readOnly -> MainSendAction.Disabled
                !draft.pendingNewSession && draft.sessionId != runtime.sessionId -> MainSendAction.Disabled
                draft.text.isNotBlank() || draft.attachments.isNotEmpty() -> send
                !draft.pendingNewSession && runtime.running -> MainSendAction.Stop
                else -> MainSendAction.Disabled
            }
        }

    internal fun sendIntent(mode: String): MainSendIntent =
        MainSendIntent(composerDraft, composerDraft.version, sendRuntime, sendAction, mode)

    internal fun canPerform(intent: MainSendIntent): Boolean =
        intent.action.enabled && intent.action == sendAction && intent.runtime === sendRuntime &&
            intent.draft === composerDraft && intent.version == composerDraft.version

    val sendEnabled: Boolean get() = sendAction.enabled

    /** 长按拖动发送模式条时是否处于「松手取消」位置（发送按钮变红）。 */
    var sendCancelling by mutableStateOf(false)

    /** 长按发送按钮浮出的模式条（Chat / Build / Yolo）。 */
    val sendMode = SendModeState()

    /** 哪些消息的工具组被手动展开：messageId → 是否展开。 */
    val expandedTools = mutableStateMapOf<String, Boolean>()

    /** 思考块折叠状态：messageId → 是否收起（缺省收起）。 */
    val reasoningCollapsed = mutableStateMapOf<String, Boolean>()

    /** 暂缓请求数（顶栏胶囊与底部提示条共用）。 */
    var deferredCount by mutableIntStateOf(0)

    /** 当前轻提示。 */
    var snack by mutableStateOf<MainSnack?>(null)

    /** 左滑工作区跟手预览的比例（0..1）。 */
    var workspacePreview by mutableFloatStateOf(0f)

    /** 仅视效，松手前不切换抽屉层级。 */
    internal var drawerPreviewPx by mutableFloatStateOf(0f)

    internal var composerTop = Float.POSITIVE_INFINITY
    internal var inputFocused = false

    /** 当前回合开始时间（「正在生成」指示的计时起点）。 */
    var runningSince by mutableStateOf<Long?>(null)

    /** 图片预览中的附件；null 表示没有打开预览。 */
    var previewImage by mutableStateOf<com.coda.mobileui.core.ZPart.FilePart?>(null)

    /** 输入框焦点请求器：选完工作区、插入斜杠命令后把焦点交回输入框。 */
    val inputFocus = FocusRequester()

    /** 软件键盘控制器（Composable 里捕获后写回）。 */
    var keyboard: SoftwareKeyboardController? = null

    /** 是否做过启动时的一次性聚焦/唤起键盘。 */
    var initialFocusDone by mutableStateOf(false)

    /** 滚动到底部的请求序号（发送消息时 +1）。 */
    var scrollToBottom by mutableIntStateOf(0)

    /** 发送按钮中心（窗口坐标，发送模式条定位用）。 */
    var sendButtonCenterWindow by mutableStateOf(Offset.Zero)

    /** 会话页根节点的窗口偏移（把按钮中心换算成页面内坐标）。 */
    var rootOriginWindow by mutableStateOf(Offset.Zero)

    /** 自动跟随到底部的版本号（新内容到达时 +1）。 */
    var followRevision by mutableIntStateOf(0)
}

/**
 * 卡片页/半屏里正文的刷新版本号。
 *
 * 半屏卡片的正文是独立组合（ComposeCodaSheet 的浮层），控制器没有 Compose 状态；
 * 子代理/工作流这类「打开期间跟随刷新」的内容由 Activity 侧的回调调用 [bump]，正文读它重组。
 */
class MainSheetRevision {
    var value by mutableIntStateOf(0)

    fun bump() {
        value++
    }
}

/** 半屏卡片里的一段说明文字（13sp，次要色）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSheetText(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(vertical = 4.dp),
    )
}

/** 半屏卡片里的一行操作：主标题 + 可选灰色说明。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSheetAction(
    text: String,
    hint: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontSize: TextUnit = 16.sp,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 14.dp),
    ) {
        Text(text = text, fontSize = fontSize, color = color)
        if (!hint.isNullOrEmpty()) {
            Text(
                text = hint,
                fontSize = 12.sp,
                color = color.copy(alpha = 0.6f),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
    }
}

/** 半屏卡片里的小节标题（14/6 间距，加粗次要色）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp),
    )
}

/** 半屏卡片里的等宽代码块（可选中）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainCodeBlock(text: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(
                text = text,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

/** 半屏卡片里的多行输入框（人设 / 自由作答）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSheetTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    minLines: Int = 1,
    singleLine: Boolean = false,
    onSubmit: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp),
        textStyle = TextStyle(color = scheme.onSurface, fontSize = 15.sp, lineHeight = 21.sp),
        cursorBrush = SolidColor(scheme.primary),
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        keyboardOptions =
            KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = if (onSubmit != null) ImeAction.Done else ImeAction.Default,
            ),
        keyboardActions =
            androidx.compose.foundation.text.KeyboardActions(
                onDone = { onSubmit?.invoke() },
            ),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && hint != null) {
                    Text(
                        text = hint,
                        fontSize = 15.sp,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                    )
                }
                Box(Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) { inner() }
            }
        },
    )
}

/** 抽屉/弹层里的一个圆形图标按钮（表层容器底色）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainCircleIconButton(
    iconRes: Int,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Box(
        modifier =
            modifier
                .clickable(onClick = onClick)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, androidx.compose.foundation.shape.CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            painter =
                androidx.compose.ui.res
                    .painterResource(iconRes),
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.padding(12.dp),
        )
    }
}

/** 一行「轻提示」条：文本 + 可选操作按钮。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSnackbarBar(
    snack: MainSnack,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
                text = snack.text,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f, fill = false),
            )
            // 只有文案没有动作时按「关闭」渲染：否则按钮点下去什么都不做（OCR medium）。
            if (snack.actionLabel != null && snack.action != null) {
                TextButton(onClick = onAction) {
                    Text(snack.actionLabel, color = MaterialTheme.colorScheme.inversePrimary)
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("关闭", color = MaterialTheme.colorScheme.inversePrimary)
                }
            }
        }
    }
}
