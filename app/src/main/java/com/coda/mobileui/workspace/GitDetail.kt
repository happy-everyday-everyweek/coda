package com.coda.mobileui.workspace

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.R
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsActionListener
import com.coda.mobileui.ui.MotionM3
import com.coda.mobileui.ui.SettingsList

internal data class GitEntry(
    val name: String,
    val key: String = "",
    val subtitle: String = "",
    val badge: String = "",
    val error: Boolean = false,
)

/** 仅拆分 porcelain v1 的 XY 列，保留原始路径（包括重命名、空格与引号）。 */
internal fun gitChangeEntry(line: String): GitEntry {
    if (line.length < 4 || line[2] != ' ') return GitEntry(line)
    val status = line.take(2)
    if (status.isBlank() || status.any { it !in " MADRCUT?!" }) return GitEntry(line)
    val conflict = status.contains("U") || status == "AA" || status == "DD"
    return GitEntry(
        name = line.drop(3),
        badge = status,
        error = conflict,
    )
}

/** Git 详情页的一块内容。 */
internal sealed interface GitDetailBlock {
    class Loading(
        val text: String,
    ) : GitDetailBlock

    class Failure(
        val text: String,
        val retry: () -> Unit,
    ) : GitDetailBlock

    class Empty(
        val text: String,
    ) : GitDetailBlock

    /** 分支、远端和文件可能有几千行，按需组合。短操作组仍然共用 SettingsList。 */
    class Group(
        val title: String,
        val entries: List<GitEntry>,
        val icon: Int,
        val empty: String = "",
    ) : GitDetailBlock

    class Rows(
        val rows: List<SettingRow>,
    ) : GitDetailBlock

    class Code(
        val text: String,
    ) : GitDetailBlock

    class Diff(
        val text: String,
        val mode: DiffMode,
    ) : GitDetailBlock

    class Input(
        initial: String,
        private val onConfirm: (String) -> Unit,
    ) : GitDetailBlock {
        // 切换标签会移除组合，草稿应跟着本次表单，而不是跟着输入框的组合。
        var value by mutableStateOf(initial)
        var invalid by mutableStateOf(false)
        private var submitted = false

        fun confirm() {
            if (submitted) return
            val text = value.trim()
            invalid = text.isEmpty()
            if (invalid) return
            submitted = true
            onConfirm(text)
        }
    }
}

/**
 * Git 标签页内部的下一级内容（#1136 起是 Compose，替换旧 GitDetailView）。
 *
 * Git 本身就是工作区的一个标签页，所以它的分支列表、提交详情、未提交改动都在**同一页**里
 * 换内容，不再新开标签、更不开界面：顶栏给返回与标题，底栏仍是工作区自己那一条。
 * 长列表按需组合，操作组交给 [SettingsList]，diff / git show 放等宽卡片。
 */
internal class GitDetailState {
    var title by mutableStateOf("")
    var subtitle by mutableStateOf<String?>(null)
    val blocks = mutableStateListOf<GitDetailBlock>()

    /** 列表行的点击分发：key 由调用方定义（bindRows 设置）。 */
    var keys: Map<String, () -> Unit> = emptyMap()

    /** 换页入场动画的触发计数与方向。 */
    var enterTick by mutableIntStateOf(0)
        private set
    var enterForward by mutableStateOf(true)
        private set

    fun setPage(
        title: String,
        subtitle: String?,
    ) {
        this.title = title
        this.subtitle = subtitle
    }

    fun playPageEnter(forward: Boolean) {
        enterForward = forward
        enterTick++
    }

    fun showLoading(text: String) {
        blocks.clear()
        blocks.add(GitDetailBlock.Loading(text))
    }

    fun showFailure(
        text: String,
        retry: () -> Unit,
    ) {
        blocks.clear()
        blocks.add(GitDetailBlock.Failure(text, retry))
    }

    fun showEmpty(text: String) {
        blocks.clear()
        blocks.add(GitDetailBlock.Empty(text))
    }

    fun showRows(
        rows: List<SettingRow>,
        groups: List<GitDetailBlock.Group> = emptyList(),
    ) {
        blocks.clear()
        blocks.addAll(groups)
        blocks.add(GitDetailBlock.Rows(rows))
    }

    /** 在已渲染的内容后面追加一张代码卡。 */
    fun appendCode(text: String) {
        blocks.add(GitDetailBlock.Code(text))
    }

    fun showCode(text: String) {
        blocks.clear()
        blocks.add(GitDetailBlock.Code(text))
    }

    /**
     * diff / 冲突内容：按文件分卡、按行着色。
     *
     * [clear] 为假时追加到当前内容后面（冲突文件页是「操作行 + 内容」的结构）。
     */
    fun showDiff(
        text: String,
        mode: DiffMode = DiffMode.DIFF,
        clear: Boolean = true,
    ) {
        if (clear) blocks.clear()
        if (text.isBlank() && mode == DiffMode.DIFF) {
            blocks.add(GitDetailBlock.Empty("没有可显示的差异"))
        } else {
            blocks.add(GitDetailBlock.Diff(text, mode))
        }
    }

    /** 后端可能返回空字符串或不完整的 diff，不能把读失败渲染成没有差异。 */
    fun showDiff(
        diff: Git.Diff,
        retry: () -> Unit,
    ) {
        if (diff.failed) {
            showFailure("读取差异失败", retry)
            if (diff.text.isBlank()) return
        }
        val body = if (diff.truncated) diff.text + "\n\n（内容过长，已截断）" else diff.text
        showDiff(body, clear = !diff.failed)
    }

    /** 输入页：草稿与校验状态由表单持有。 */
    fun showInput(
        initial: String,
        onConfirm: (String) -> Unit,
    ) {
        blocks.clear()
        lateinit var input: GitDetailBlock.Input
        input = GitDetailBlock.Input(initial) { if (blocks.singleOrNull() === input) onConfirm(it) }
        blocks.add(input)
    }
}

/** Git 详情页（Compose）。切层重置列表，读完成只淡入内容，不再完整走一次导航动画。 */
@Composable
@Suppress("FunctionName")
internal fun GitDetailPane(
    state: GitDetailState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    writing: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(modifier.fillMaxSize().background(scheme.surface)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalIconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = state.title,
                    style = type.titleLarge,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                state.subtitle?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = type.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (writing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        key(state.enterTick) {
            val first = state.blocks.firstOrNull()
            val progress = remember(first) { Animatable(0f) }
            val initial = remember { first }
            val entering = first === initial
            LaunchedEffect(progress) {
                val duration = if (entering) Motion.PANEL_MS else Motion.SETTLE_MS
                progress.animateTo(1f, tween(duration.toInt(), easing = MotionM3))
            }
            LazyColumn(
                modifier =
                    Modifier.fillMaxWidth().weight(1f).graphicsLayer {
                        alpha = progress.value
                        if (entering) {
                            translationX = (1f - progress.value) * 12.dp.toPx() * if (state.enterForward) 1f else -1f
                        }
                    },
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                state.blocks.forEach { block ->
                    when (block) {
                        is GitDetailBlock.Group -> {
                            gitGroup(block, state)
                        }

                        is GitDetailBlock.Loading -> {
                            item { GitMessage(block.text, loading = true) }
                        }

                        is GitDetailBlock.Empty -> {
                            item { GitMessage(block.text) }
                        }

                        is GitDetailBlock.Failure -> {
                            item {
                                GitMessage(block.text, retry = { if (block in state.blocks) block.retry() })
                            }
                        }

                        is GitDetailBlock.Rows -> {
                            item { SettingsList(rows = block.rows, listener = detailListener(state, block)) }
                        }

                        is GitDetailBlock.Code -> {
                            item { DetailCodeCard(block.text) }
                        }

                        is GitDetailBlock.Diff -> {
                            item { DiffContent(text = block.text, mode = block.mode) }
                        }

                        is GitDetailBlock.Input -> {
                            item { DetailInput(block, onBack) }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.gitGroup(
    group: GitDetailBlock.Group,
    state: GitDetailState,
) {
    item {
        WsSectionHeader("${group.title} · ${group.entries.size}")
        if (group.entries.isEmpty()) WsHint(group.empty)
    }
    itemsIndexed(group.entries) { index, entry ->
        val scheme = MaterialTheme.colorScheme
        val top = if (index == 0) 16.dp else 4.dp
        val bottom = if (index == group.entries.lastIndex) 16.dp else 4.dp
        val interactive = entry.key.isNotEmpty()
        val action =
            if (interactive) {
                Modifier.clickable(role = Role.Button) {
                    if (group in state.blocks) state.keys[entry.key]?.invoke()
                }
            } else {
                Modifier
            }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 1.dp)
                .clip(RoundedCornerShape(top, top, bottom, bottom))
                .background(scheme.surfaceContainer)
                .then(action)
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (interactive) {
                Icon(painterResource(group.icon), null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            } else {
                GitBadge(entry.badge.replace(" ", "·"), error = entry.error)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.subtitle.isNotEmpty()) {
                    Text(entry.subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            if (interactive) {
                if (entry.badge.isNotEmpty()) GitBadge(entry.badge, error = entry.error)
                Icon(painterResource(R.drawable.ic_chevron_right), null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
@Suppress("FunctionName")
internal fun GitBadge(
    text: String,
    error: Boolean = false,
) {
    if (text.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = if (error) scheme.errorContainer else scheme.primaryContainer,
        contentColor = if (error) scheme.onErrorContainer else scheme.onPrimaryContainer,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
@Suppress("FunctionName")
internal fun GitMessage(
    text: String,
    loading: Boolean = false,
    retry: (() -> Unit)? = null,
    icon: Int = R.drawable.ic_info,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
        } else {
            Icon(
                painterResource(if (retry == null) icon else R.drawable.ic_state_error),
                contentDescription = null,
                tint = if (retry == null) scheme.primary else scheme.error,
                modifier = Modifier.size(32.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = if (retry == null) scheme.onSurfaceVariant else scheme.error,
        )
        if (retry != null) GitButton("重试", onClick = retry)
    }
}

@Composable
private fun detailListener(
    state: GitDetailState,
    block: GitDetailBlock.Rows,
): SettingsActionListener =
    remember(state, block) {
        object : SettingsActionListener {
            override fun onRadioSelect(key: String) = Unit

            override fun onToggleChange(
                key: String,
                checked: Boolean,
            ) = Unit

            override fun onValueClick(key: String) {
                if (block in state.blocks) state.keys[key]?.invoke()
            }
        }
    }

/** 等宽代码卡：git show / 合并输出可长按复制。 */
@Composable
@Suppress("FunctionName")
private fun DetailCodeCard(text: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
    ) {
        SelectionContainer {
            Text(
                text = text.ifEmpty { "没有内容" },
                color = scheme.onSurface,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
        }
    }
}

@Composable
@Suppress("FunctionName")
private fun DetailInput(
    block: GitDetailBlock.Input,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = block.value,
            onValueChange = {
                block.value = it
                if (it.isNotBlank()) block.invalid = false
            },
            singleLine = true,
            isError = block.invalid,
            supportingText = if (block.invalid) ({ Text("不能为空") }) else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { block.confirm() }),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onBack) { Text("取消") }
            GitButton("确定", onClick = block::confirm)
        }
    }
}

/** 只缩放可见按钮，布局和 48dp 点击区域不随按压抖动。 */
@Composable
@Suppress("FunctionName")
internal fun GitButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale =
        animateFloatAsState(
            if (pressed && enabled) 0.97f else 1f,
            tween(if (pressed) Motion.TAP_MS.toInt() else Motion.SETTLE_MS.toInt(), easing = MotionM3),
            label = "gitButtonPress",
        )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = source,
        modifier =
            modifier.heightIn(min = 48.dp).graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            },
        colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    ) { Text(label) }
}
