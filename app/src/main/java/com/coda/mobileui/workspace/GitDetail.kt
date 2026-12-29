package com.coda.mobileui.workspace

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.R
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsActionListener
import com.coda.mobileui.ui.SettingsList

/** Git 详情页的一块内容。 */
internal sealed interface GitDetailBlock {
    class Loading(
        val text: String,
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
        val onConfirm: (String) -> Unit,
    ) : GitDetailBlock {
        // 切换标签会移除组合，草稿应跟着本次表单，而不是跟着输入框的组合。
        var value by mutableStateOf(initial)
    }
}

/**
 * Git 标签页内部的下一级内容（#1136 起是 Compose，替换旧 GitDetailView）。
 *
 * Git 本身就是工作区的一个标签页，所以它的分支列表、提交详情、未提交改动都在**同一页**里
 * 换内容，不再新开标签、更不开界面：顶栏给返回与标题，底栏仍是工作区自己那一条。
 * 列表交给 [SettingsList] 渲染（设置页的 MD3 分组卡片），diff / git show 放等宽卡片。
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

    /** 用 MD3 分组卡片渲染一组行。 */
    fun showRows(rows: List<SettingRow>) {
        blocks.clear()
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
        blocks.add(GitDetailBlock.Diff(text, mode))
    }

    /** 输入页：一个输入框 + 一行「确定」。 */
    fun showInput(
        initial: String,
        onConfirm: (String) -> Unit,
    ) {
        blocks.clear()
        blocks.add(GitDetailBlock.Input(initial, onConfirm))
    }
}

/** Git 详情页（Compose）。 */
@Composable
@Suppress("FunctionName")
internal fun GitDetailPane(
    state: GitDetailState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scroll = rememberScrollState()
    val offset = remember { Animatable(0f) }
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(state.enterTick) {
        // 整页内容被替换时把滚动位置归零：不复位的话从长页跳到短页会停在旧滚动深度上。
        scroll.scrollTo(0)
        if (state.enterTick > 0) {
            // 切页入场：内容轻微横移 + 淡入，方向与"进入更深一层"一致。
            offset.snapTo(if (state.enterForward) 10f else -10f)
            alpha.snapTo(0f)
            alpha.animateTo(1f, tween(Motion.PANEL_MS.toInt()))
            offset.animateTo(0f, tween(Motion.PANEL_MS.toInt()))
        }
    }
    Column(modifier.fillMaxSize().background(scheme.surface)) {
        Box(
            modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(scheme.surfaceContainerHigh)
                        .clickable { onBack() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "返回",
                    tint = scheme.onSurface,
                )
            }
        }
        Text(
            text = state.title,
            color = scheme.onSurface,
            fontSize = 21.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp),
        )
        val subtitle = state.subtitle
        if (!subtitle.isNullOrEmpty()) {
            Text(
                text = subtitle,
                color = scheme.onSurfaceVariant,
                fontSize = 12.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 2.dp, end = 16.dp, bottom = 8.dp),
            )
        } else {
            Spacer(Modifier.height(8.dp))
        }
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(scroll)
                    .graphicsLayer {
                        translationX = offset.value * density.density
                        this.alpha = alpha.value
                    }.padding(bottom = 24.dp),
        ) {
            state.blocks.forEach { block ->
                when (block) {
                    is GitDetailBlock.Loading -> {
                        DetailHint(block.text)
                    }

                    is GitDetailBlock.Rows -> {
                        SettingsList(
                            rows = block.rows,
                            modifier = Modifier.fillMaxWidth(),
                            listener = detailListener(state),
                        )
                    }

                    is GitDetailBlock.Code -> {
                        DetailCodeCard(block.text)
                    }

                    is GitDetailBlock.Diff -> {
                        DiffContent(text = block.text, mode = block.mode)
                    }

                    is GitDetailBlock.Input -> {
                        DetailInput(block)
                    }
                }
            }
        }
    }
}

/** 行交互统一转发给宿主的行回调（与旧 GitDetailView 的监听器同义）。 */
@Composable
private fun detailListener(state: GitDetailState): SettingsActionListener =
    remember(state) {
        object : SettingsActionListener {
            override fun onRadioSelect(key: String) {
                state.keys[key]?.invoke()
            }

            override fun onToggleChange(
                key: String,
                checked: Boolean,
            ) {
                state.keys[key]?.invoke()
            }

            override fun onValueClick(key: String) {
                state.keys[key]?.invoke()
            }
        }
    }

@Composable
@Suppress("FunctionName")
private fun DetailHint(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 8.dp, end = 16.dp, bottom = 8.dp),
    )
}

/** 等宽代码卡：git show / 合并输出这类纯文本。 */
@Composable
@Suppress("FunctionName")
private fun DetailCodeCard(text: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Text(
            text = text.ifEmpty { "没有内容" },
            color = scheme.onSurfaceVariant,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

/** 输入页：一个输入框 + 一行「确定」。 */
@Composable
@Suppress("FunctionName")
private fun DetailInput(block: GitDetailBlock.Input) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Box(Modifier.fillMaxWidth().padding(14.dp)) {
            BasicTextField(
                value = block.value,
                onValueChange = { block.value = it },
                singleLine = true,
                textStyle = TextStyle(color = scheme.onSurface, fontSize = 15.sp),
                cursorBrush = SolidColor(scheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    SettingsList(
        rows = listOf(SettingRow.Value("确定", "输入框为空时不会提交", "confirm")),
        modifier = Modifier.fillMaxWidth(),
        listener =
            object : SettingsActionListener {
                override fun onRadioSelect(key: String) = Unit

                override fun onToggleChange(
                    key: String,
                    checked: Boolean,
                ) = Unit

                override fun onValueClick(key: String) {
                    if (key != "confirm") return
                    // 行文案承诺「为空时不会提交」，校验必须在处理器里，不能只靠调用方。
                    // 但空值不能静默（OCR low #831）：原来直接吞掉，用户点确定毫无反应，
                    // 看起来像按钮坏了。这里给出提示。
                    val text = block.value.trim()
                    if (text.isEmpty()) {
                        Toast.makeText(context, "不能为空", Toast.LENGTH_SHORT).show()
                    } else {
                        block.onConfirm(text)
                    }
                }
            },
    )
}
