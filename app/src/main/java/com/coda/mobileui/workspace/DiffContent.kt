package com.coda.mobileui.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.R

/** 单张文件卡最多渲染的行数：超过只给「还有 N 行未显示」的提示，统计行会标注。 */
private const val FILE_CARD_LINE_LIMIT = 600

/** diff 的展示模式：普通 diff 或冲突文件（只认冲突标记）。 */
internal enum class DiffMode { DIFF, CONFLICT }

/** 一张文件卡：文件名、内容行与逐行分类（与 [lines] 等长）。 */
private data class DiffGroup(
    val name: String,
    val lines: List<String>,
    val kinds: List<DiffLineKind>,
)

/**
 * diff 分组结果：只保留前 [DiffBudget.MAX_FILES] 组内容，[total] 仍是真实文件数，
 * [hasPreamble] 显式标记第 0 组是否为无名前导组（提交头），
 * [kinds] 是整段 lines 的分类结果（OCR r1）：classify 一次，stat 与各卡片共用。
 */
private class DiffRender(
    val groups: List<DiffGroup>,
    val total: Int,
    val hasPreamble: Boolean,
    val kinds: List<DiffLineKind>,
    val lines: List<String>,
    val truncated: Boolean,
    val renderCapped: Boolean,
)

/**
 * 按 `diff --git` 切开；前面若有提交头之类的行，单独成一组。
 * 分类在入口处统一跑一遍（OCR r1）：conflict 分支无状态，diff 分支只在
 * `diff --git` 处重置 hunk 状态，而组的首行恰是 `diff --git`，切片后
 * 每组 kinds 与逐组单独 classify 的结果一致。
 */
private fun groupDiff(
    raw: String,
    mode: DiffMode,
): DiffRender {
    // 先截到预算内：后面的 split 与逐文件建卡片都在这个上界之内进行。
    val trimmed = DiffBudget.trimText(raw)
    val lines = trimmed.text.split('\n')
    val kinds = DiffLines.classify(lines, conflict = mode == DiffMode.CONFLICT)
    // 同名文件并进同一张卡片（OCR low #828）：拼接两段 diff 时同一文件会出现
    // 两条 `diff --git`，而 DiffLines.stat 是按名字去重的。原来这里逐条建卡，
    // 于是统计行说「1 个文件」、界面却是两张卡，省略提示也按未去重数算。
    val byName = LinkedHashMap<String, MutableList<String>>()
    val kindsByName = LinkedHashMap<String, MutableList<DiffLineKind>>()
    // 已被丢弃的超预算文件名：拼接两段 diff 时同一文件会出现两条 `diff --git`，
    // 被丢弃的文件重复出现时不能再次 total++，否则省略提示会虚报（OCR r1）。
    val droppedNames = HashSet<String>()
    val preamble = mutableListOf<String>()
    val preambleKinds = mutableListOf<DiffLineKind>()
    var current: MutableList<String>? = null
    var currentKinds: MutableList<DiffLineKind>? = null
    // 当前是否在被丢弃的超预算文件里：这些行一行都不保留，连 diff 头本身也是。
    var overBudget = false
    var total = 0
    for ((index, line) in lines.withIndex()) {
        if (line.startsWith("diff --git ")) {
            // "diff --git a/lib/x.kt b/lib/x.kt" 取后半段，路径更好读。
            // 文件名解析统一走 DiffLines，避免两份实现漂移。
            val name = DiffLines.fileName(line.removePrefix("diff --git ").trim())
            val existing = byName[name]
            if (existing != null) {
                current = existing
                currentKinds = kindsByName[name]
                overBudget = false
            } else if (name in droppedNames) {
                // 已被丢弃的超预算文件再次出现：继续丢行，但不重复计数（OCR r1）。
                overBudget = true
                current = null
                currentKinds = null
            } else {
                total++
                // 卡片数到上限后不再累积内容：后面的文件只计数，不保存行，也不建卡片。
                // 预算按文件数（total）算，preamble 不占额（#777）。
                // 超预算文件的行直接丢弃（OCR high）：原实现把它们倒进 preamble，
                // 被当成提交头渲染成一张无名卡片，还虚增 groups 与 total 的差。
                overBudget = total > DiffBudget.MAX_FILES
                current =
                    if (overBudget) {
                        droppedNames.add(name)
                        null
                    } else {
                        mutableListOf<String>().also { byName[name] = it }
                    }
                currentKinds =
                    if (overBudget) {
                        null
                    } else {
                        mutableListOf<DiffLineKind>().also { kindsByName[name] = it }
                    }
            }
        }
        if (overBudget) continue
        // kinds 与行同源同序：按组并行收集（同一文件两段 diff 的行不连续，
        // 不能按偏移切 kinds，只能逐行归组）。
        val kind = kinds[index]
        if (current != null) {
            current.add(line)
            currentKinds?.add(kind)
        } else {
            preamble.add(line)
            preambleKinds.add(kind)
        }
    }
    // 交给 DiffGroup 的一律是副本：Group.lines 声明成 List，实际别名可变缓冲会被后续改动带跑。
    val groups = byName.map { (name, list) -> DiffGroup(name, list.toList(), kindsByName[name].orEmpty()) }.toMutableList()
    // 没有 diff 头的纯文本也会成一组，放在最前面；是否成组显式带回给调用方。
    // 只有真的有内容才算前导组（OCR medium）：diff 文本以空行开头时，
    // preamble 里是空串，isNotEmpty 会凭空渲染一张无名空卡片。
    val hasPreamble = preamble.any { it.isNotBlank() }
    if (hasPreamble) groups.add(0, DiffGroup("", preamble.toList(), preambleKinds.toList()))
    // total 只数 diff --git 头、前导组不占数。
    val renderCapped = groups.any { it.lines.size > FILE_CARD_LINE_LIMIT }
    return DiffRender(groups, total, hasPreamble, kinds, lines, trimmed.truncated, renderCapped)
}

/**
 * diff 的展示（Compose 版，#1136；替换旧 DiffView）。
 *
 * 顶部给一行统计（文件数、增删行数），下面按文件各给一张与列表同形的卡片，
 * 文件名单独一行，内容按行着色——新增行绿、删除行红、hunk 头用主色、文件头弱化。
 * 冲突文件也走这里（[DiffMode.CONFLICT]）：`<<<<<<<` 红、`=======` 主色、`>>>>>>>` 绿。
 */
@Composable
@Suppress("FunctionName")
internal fun DiffContent(
    text: String,
    mode: DiffMode = DiffMode.DIFF,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val green = colorResource(R.color.diff_added)
    val red = colorResource(R.color.diff_removed)
    if (text.isBlank()) {
        DiffHint("没有内容", modifier)
        return
    }
    val render = remember(text, mode) { groupDiff(text, mode) }
    Column(modifier.fillMaxWidth()) {
        if (mode == DiffMode.DIFF) {
            // 统计交给 DiffLines：它维护 hunk 状态，hunk 内的 ---/+++ 内容行不会被漏计（#499）。
            // 分类一次、两处复用（OCR r1）：kinds 统一 classify 后同时喂给 stat 与各卡片着色。
            val stat = remember(render) { DiffLines.stat(render.lines, render.kinds) }
            val summary =
                buildString {
                    if (stat.files > 0) append("${stat.files} 个文件 · ")
                    append("+${stat.added}")
                    append(" −${stat.removed}")
                    // 截断时计数只覆盖已加载部分（OCR #821）：不标注会被当成全量。
                    if (render.truncated) append("（统计仅含已加载部分）")
                    // 单卡渲染按上限截断（OCR medium）：+/- 计数覆盖已加载全文，
                    // 渲染出来的行可能更少，不标注会被当成全量。
                    if (render.renderCapped) append("（单卡过长，渲染有截断）")
                }
            Text(
                text = summary,
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 2.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        // preamble（提交头等非 diff 组）不占文件卡预算（#777）：total 只数
        // diff --git 头，groups 却可能多一个前导组。
        val preamble = if (render.hasPreamble) render.groups.first() else null
        val fileGroups = if (render.hasPreamble) render.groups.drop(1) else render.groups
        val visible = DiffBudget.visibleFiles(render.total)
        preamble?.let { DiffFileCard(it, green, red) }
        for (group in fileGroups.take(visible.visible)) DiffFileCard(group, green, red)
        val omitted = render.total - minOf(visible.visible, fileGroups.size)
        if (omitted > 0) DiffHint("还有 $omitted 个文件未渲染，先用文件列表查看")
        if (render.truncated) DiffHint("diff 过长，已截断显示")
    }
}

@Composable
@Suppress("FunctionName")
private fun DiffHint(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        modifier = modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 16.dp, bottom = 8.dp),
    )
}

/** 一张文件卡：与设置页同形（surfaceContainerLow、圆角 16dp、零描边零阴影）。 */
@Composable
@Suppress("FunctionName")
private fun DiffFileCard(
    group: DiffGroup,
    green: Color,
    red: Color,
) {
    val scheme = MaterialTheme.colorScheme
    val body =
        remember(group, green, red, scheme.primary, scheme.onSurfaceVariant) {
            // 单文件过长时截断：一张卡片塞几千行只会卡住滚动。
            styledDiff(
                group.lines.take(FILE_CARD_LINE_LIMIT),
                group.kinds.take(FILE_CARD_LINE_LIMIT),
                green,
                red,
                scheme.primary,
                scheme.onSurfaceVariant,
            )
        }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 12.dp)) {
            if (group.name.isNotEmpty()) {
                Text(
                    text = group.name,
                    color = scheme.primary,
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = body,
                color = scheme.onSurfaceVariant,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
            if (group.lines.size > FILE_CARD_LINE_LIMIT) {
                Text(
                    text = "（还有 ${group.lines.size - FILE_CARD_LINE_LIMIT} 行未显示）",
                    color = scheme.onSurfaceVariant,
                    fontSize = 11.5.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/** 逐行着色：分类由 groupDiff 统一跑一遍后传入（OCR r1）。 */
private fun styledDiff(
    lines: List<String>,
    kinds: List<DiffLineKind>,
    green: Color,
    red: Color,
    primary: Color,
    variant: Color,
): AnnotatedString =
    buildAnnotatedString {
        lines.forEachIndexed { index, line ->
            val start = length
            append(line)
            val color =
                when (kinds.getOrNull(index)) {
                    DiffLineKind.CONFLICT_OURS -> red
                    DiffLineKind.CONFLICT_THEIRS -> green
                    DiffLineKind.CONFLICT_SEPARATOR -> primary
                    DiffLineKind.HUNK_HEADER -> primary
                    DiffLineKind.FILE_HEADER -> variant
                    DiffLineKind.ADDED -> green
                    DiffLineKind.REMOVED -> red
                    DiffLineKind.CONTEXT -> null
                    null -> null
                }
            if (color != null) {
                addStyle(SpanStyle(color = color), start, length)
            }
            if (index != lines.lastIndex) append('\n')
        }
    }
