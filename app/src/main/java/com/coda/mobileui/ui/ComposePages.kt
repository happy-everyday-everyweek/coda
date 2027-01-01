package com.coda.mobileui.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.coda.mobileui.Motion
import com.coda.mobileui.R
import com.coda.mobileui.personal.CodaBotMessage
import com.coda.mobileui.personal.CodaBotProfile
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * CodaBot 页（Compose 版，#1136）。
 *
 * 主界面内容区里与会话、设置同级的一个页面：不做成独立 Activity，抽屉里的 Bot 与新对话、
 * 已有会话、设置是同一层，打开只切换内容区，返回时回到原来的会话；运行时随页面开关。
 *
 * 界面全部由 [BotPageState] 的 Compose 状态驱动：聊天列表（LazyColumn，按 key 保持
 * 「加载更早」的滚动锚点）、顶栏、宠物条（可拖动）、引用条与输入区。业务逻辑
 * （运行时生命周期、代际守卫、语音/附件）在 [BotPageState] 里，与原 View 版逐条对应。
 *
 * @param host 宿主 Activity（用于读人设、起运行时、弹 Toast）。
 * @param onClose 顶栏返回键：退出本页，回到原来的会话。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun CodaBotPage(
    host: Activity,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    // 语音识别 / 附件选择：用 ActivityResultLauncher 取代旧版 startActivityForResult
    // 与主界面的 handleActivityResult 转交。
    var documentRequest by remember { mutableIntStateOf(0) }
    val state =
        remember {
            BotPageState(
                host = host,
                openDocument = { documentRequest++ },
            )
        }
    val voiceLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val text =
                if (result.resultCode == Activity.RESULT_OK) {
                    result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                } else {
                    null
                }
            state.handleVoiceResult(text.orEmpty())
        }
    val documentLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) state.importAttachment(uri)
        }
    LaunchedEffect(state.recognizerRequest) {
        state.launchPendingRecognizer {
            val intent =
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "说吧，我在听")
                }
            voiceLauncher.launch(intent)
        }
    }
    LaunchedEffect(documentRequest) {
        if (documentRequest <= 0) return@LaunchedEffect
        try {
            documentLauncher.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            // 没有文档选择器：旧行为是静默忽略，不打断输入。
        }
    }
    // 页面进出组合即开/关：每次进入都按最新配置重建界面与运行时；宿主切后台时收掉录音。
    DisposableEffect(state) {
        val owner = host as? LifecycleOwner
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) state.onHostPause()
            }
        owner?.lifecycle?.addObserver(observer)
        state.open()
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            state.close()
        }
    }

    Box(modifier.fillMaxSize().background(scheme.surface)) {
        Column(Modifier.fillMaxSize()) {
            BotTopBar(profile = state.profile, onBack = onClose, onCleanup = state::clearUnusedAttachments)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val listState = rememberLazyListState()
                // 新消息到达（scrollTick 自增）时滚到底；加载更早不触发，LazyColumn 按 key
                // 记住首个可见项，插入到顶部不会让视口跳动（#149）。
                LaunchedEffect(state.scrollTick) {
                    // 条目按状态现算（列表头部的系统提示 / 加载更早各占一项），
                    // 不读 layoutInfo：特效在布局前跑，那里拿到的还是上一帧的条目数。
                    val extra =
                        (if (state.systemHint != null) 1 else 0) +
                            (if (state.olderRemaining.isNotEmpty()) 1 else 0)
                    val count = state.rendered.size + extra
                    if (count > 0) listState.scrollToItem(count - 1)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                ) {
                    val hint = state.systemHint
                    if (hint != null) {
                        item(key = "system-hint") { SystemHint(hint) }
                    }
                    if (state.olderRemaining.isNotEmpty()) {
                        item(key = "load-earlier") {
                            LoadEarlierButton(state.olderRemaining.size) { state.loadEarlier() }
                        }
                    }
                    items(state.rendered, key = { it.id }) { message ->
                        MessageBubble(
                            message = message,
                            profile = state.profile,
                            onLongPress = { state.quoteReply(message) },
                        )
                    }
                }
            }
            // 宠物条：常驻在输入框上方，可拖动；松手按重力落回输入框上沿（地面）。
            if (state.petVisible) {
                BotPetBar(state)
            }
            val pending = state.pendingReply
            if (pending != null) {
                ReplyBar(
                    message = pending,
                    profile = state.profile,
                    onClear = { state.clearReply() },
                )
            }
            BotComposer(state)
        }
    }
}

/** 聊天页顶栏；清理只涉及本机未引用的副本，需再次确认。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun BotTopBar(
    profile: CodaBotProfile,
    onBack: () -> Unit,
    onCleanup: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(scheme.surface)
                .statusBarsPadding()
                .height(56.dp)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = "返回",
                tint = scheme.onSurface,
            )
        }
        CodaBotAvatar(profile = profile, modifier = Modifier.padding(start = 4.dp).size(36.dp))
        Text(
            text = profile.name,
            color = scheme.onSurface,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        BotAttachmentCleanupButton(onCleanup)
    }
}

@Suppress("FunctionName")
@Composable
internal fun BotAttachmentCleanupButton(onCleanup: () -> Unit) {
    var confirmCleanup by remember { mutableStateOf(false) }
    if (confirmCleanup) {
        AlertDialog(
            onDismissRequest = { confirmCleanup = false },
            title = { Text("清理未使用的附件？") },
            text = {
                Text(
                    "附件副本上限为 100 MB 或 256 个。导入满 7 天的闲置副本会自动清理。\n\n" +
                        "立即清理也会删除不足 7 天的闲置副本，不影响原文件、当前输入、使用中或本机聊天记录中的附件。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmCleanup = false
                    onCleanup()
                }) { Text("立即清理") }
            },
            dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text("取消") } },
        )
    }
    TextButton(onClick = { confirmCleanup = true }) { Text("清理附件") }
}

/** 一条消息气泡：用户内容原样显示，Bot 回复按 Markdown 渲染；长按设为引用回复。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MessageBubble(
    message: CodaBotMessage,
    profile: CodaBotProfile,
    onLongPress: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val user = message.fromUser
    val textColor = if (user) scheme.onPrimary else scheme.onSurface
    val baseStyle = TextStyle(color = textColor, fontSize = 15.5.sp, lineHeight = 21.sp)
    // Bot 的回复同样按 Markdown 渲染；用户自己输入的内容保持原样。
    // 按消息文本/颜色缓存：markdownAnnotated 要跑十几个正则，不能每次重组都重算（OCR medium）。
    val body =
        if (user) {
            AnnotatedString(message.text)
        } else {
            remember(message.text, textColor) {
                markdownAnnotated(text = message.text, renderEnabled = true, baseStyle = baseStyle)
            }
        }
    // 0.78 屏宽上限：长消息不能顶到对侧去（与旧版同口径）。
    val cap = (LocalConfiguration.current.screenWidthDp * 0.78f).dp
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = if (user) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            color = if (user) scheme.primary else scheme.surfaceContainerHigh,
            shape = RoundedCornerShape((if (profile.bubbleStyle == 1) 15 else 19).dp),
            modifier =
                Modifier
                    .widthIn(max = cap)
                    .pointerInput(message.id) {
                        detectTapGestures(onLongPress = { onLongPress() })
                    },
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                if (message.replyToText.isNotBlank()) {
                    val who = if (message.replyToFromUser) profile.userName else profile.name
                    Text(
                        text = "$who：${message.replyToText}",
                        // 用户气泡底是 primary：引用预览不能再用 surface 系次要色，否则对比度很低
                        // （正文本身已切 onPrimary；OCR low）。
                        color = if (user) scheme.onPrimary.copy(alpha = 0.8f) else scheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                Text(text = body, style = baseStyle)
            }
        }
    }
}

/** 空会话的系统提示。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun SystemHint(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 12.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 12.dp),
    )
}

/** 顶部的「加载更早」按钮：按批把更早的消息插到最上面。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun LoadEarlierButton(
    count: Int,
    onClick: () -> Unit,
) {
    Text(
        text = "加载更早的 $count 条",
        color = MaterialTheme.colorScheme.primary,
        fontSize = 12.sp,
        textAlign = TextAlign.Center,
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 12.dp),
    )
}

/** 引用回复条：显示正在回复谁、回复什么，右侧 × 取消。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun ReplyBar(
    message: CodaBotMessage,
    profile: CodaBotProfile,
    onClear: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val who = if (message.fromUser) profile.userName else profile.name
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "回复 $who：${message.text.take(40)}",
            color = scheme.onSurfaceVariant,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "×",
            color = scheme.onSurfaceVariant,
            fontSize = 18.sp,
            modifier = Modifier.clickable(onClick = onClear).padding(horizontal = 10.dp),
        )
    }
}

/**
 * 宠物条（可拖动）。
 *
 * 拖到消息区域也可以；松手时如果明显高于输入框上沿，就当它站在消息内容上、停在落点，
 * 否则回到地面（输入框上沿）——与旧版 OnTouchListener 的碰撞箱口径一致。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun BotPetBar(state: BotPageState) {
    val offset = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val dragBase = remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    var barWidth by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    // 形象条本身是 match_parent，横向可移范围按内容宽度（46dp 形象 + 两侧 18dp 内边距）算。
    val contentWidthPx = with(density) { (46.dp + 18.dp * 2).toPx() }
    val maxXPx = (barWidth - contentWidthPx).coerceAtLeast(0f)
    val minYPx = with(density) { -280.dp.toPx() }
    val groundPx = with(density) { -40.dp.toPx() }
    Box(modifier = Modifier.fillMaxWidth().onSizeChanged { barWidth = it.width }) {
        PetBar(
            state = state.pet,
            modifier =
                Modifier
                    .offset { IntOffset(offset.value.x.roundToInt(), offset.value.y.roundToInt()) }
                    .pointerInput(maxXPx, minYPx, groundPx) {
                        detectDragGestures(
                            onDragStart = {
                                dragBase.value = offset.value
                                scope.launch { offset.stop() }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val next = dragBase.value + dragAmount
                                val target =
                                    Offset(
                                        next.x.coerceIn(0f, maxXPx),
                                        next.y.coerceIn(minYPx, 0f),
                                    )
                                // 同步推进基准值，避免多个 snapTo 协程都读到同一个旧 offset
                                // 而把拖动量重复应用或丢掉（OCR medium）。
                                dragBase.value = target
                                scope.launch { offset.snapTo(target) }
                            },
                            onDragEnd = {
                                if (offset.value.y > groundPx) {
                                    scope.launch { offset.animateTo(Offset.Zero, tween(Motion.STANDARD.toInt())) }
                                }
                            },
                            onDragCancel = {
                                scope.launch { offset.animateTo(Offset.Zero, tween(Motion.STANDARD.toInt())) }
                            },
                        )
                    },
        )
    }
}

/** 录音操作与草稿分开：输入、引用或附加文件都不能让停止/取消入口消失。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun BotComposer(state: BotPageState) {
    Column(Modifier.fillMaxWidth()) {
        val phase = state.voicePhase
        val status =
            when (phase) {
                BotPageState.VoicePhase.STARTING -> "正在启动录音…"
                BotPageState.VoicePhase.RECORDING -> "正在录音"
                BotPageState.VoicePhase.STOPPING -> "正在停止录音…"
                BotPageState.VoicePhase.TRANSCRIBING -> "正在识别…"
                BotPageState.VoicePhase.IDLE -> null
            }
        if (status != null) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(status, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = state::cancelVoiceInput) {
                    Text(if (phase == BotPageState.VoicePhase.TRANSCRIBING) "取消识别" else "取消录音")
                }
                if (state.recording) {
                    TextButton(onClick = { state.finishRecording() }) { Text("停止并转写") }
                }
            }
        }
        BotInputRow(state)
    }
}

/** 输入区：附件加号 + 圆角输入框（Markdown 即时渲染）+ 语音 / 发送按钮。 */
@Suppress("FunctionName")
@Composable
private fun BotInputRow(state: BotPageState) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 10.dp, end = 14.dp, top = 4.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        // 加号给一层圆形底：主题容器色，直径 44dp，图标内缩一圈。
        Box(
            modifier =
                Modifier
                    .padding(end = 6.dp, bottom = 5.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerHigh)
                    .clickable { state.pickAttachment() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_add),
                contentDescription = "添加附件",
                tint = scheme.onSurface,
                modifier = Modifier.size(24.dp),
            )
        }
        Surface(
            color = scheme.surfaceContainer,
            shape = RoundedCornerShape(25.dp),
            modifier = Modifier.weight(1f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    // 与发送/麦克风切换同一判据（isNotBlank）：只敲空格时显示提示与麦克风，
                    // 不会出现「无提示 + 麦克风点了没反应」的死角（OCR low）。
                    if (state.input.isBlank()) {
                        Text(
                            text = "和${state.profile.name}说点什么",
                            color = scheme.onSurfaceVariant,
                            fontSize = 16.sp,
                            modifier = Modifier.padding(start = 10.dp, top = 11.dp, end = 8.dp, bottom = 11.dp),
                        )
                    }
                    MarkdownEditor(
                        value = state.input,
                        onValueChange = { state.input = it },
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, top = 11.dp, end = 8.dp, bottom = 11.dp)
                                .heightIn(max = 110.dp),
                    )
                }
                val showAction = !state.recording && state.voicePhase != BotPageState.VoicePhase.STOPPING
                if (showAction && state.input.isNotBlank()) {
                    Box(
                        modifier =
                            Modifier
                                .padding(vertical = 4.dp)
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(scheme.primary)
                                .clickable { state.sendMessage() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_up),
                            contentDescription = "发送",
                            tint = scheme.onPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                } else if (showAction) {
                    Box(
                        modifier =
                            Modifier
                                .padding(vertical = 4.dp)
                                .size(40.dp)
                                .clip(CircleShape)
                                .clickable { state.startVoiceInput() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = "语音输入",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}
