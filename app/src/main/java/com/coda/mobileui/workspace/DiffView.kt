package com.coda.mobileui.workspace

import android.app.Activity
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.coda.mobileui.R
import com.google.android.material.card.MaterialCardView

/** 单张文件卡最多渲染的行数：超过只给「还有 N 行未显示」的提示，统计行会标注。 */
private const val FILE_CARD_LINE_LIMIT = 600

/**
 * diff 的展示视图。
 *
 * 不再是一段没有任何标记的等宽文本，而是：顶部给一行统计（文件数、增删行数），
 * 下面按文件各给一张与列表同形的卡片，文件名单独一行，内容按行着色——
 * 新增行绿、删除行红、hunk 头用主色、文件头弱化。
 *
 * 冲突文件也走这里（[Mode.CONFLICT]）：整段取一边之后仍要能看清冲突标记在哪，
 * 所以 `<<<<<<<` 红、`=======` 主色、`>>>>>>>` 绿。
 */
internal class DiffView(
    private val activity: Activity,
) : LinearLayout(activity) {
    enum class Mode { DIFF, CONFLICT }

    private class Group(
        val name: String,
        val lines: List<String>,
        /** 与 [lines] 等长的分类结果（OCR r1）：render() 统一 classify 一次后按组分发，卡片着色不再重跑。 */
        val kinds: List<DiffLineKind>,
    )

    private val margin = resources.getDimensionPixelSize(R.dimen.settings_card_margin)

    // 增删色走资源，浅色/深色各有一套；写死 ARGB 在浅色主题下对比度不足（#501）。
    private val green = ContextCompat.getColor(activity, R.color.diff_added)
    private val red = ContextCompat.getColor(activity, R.color.diff_removed)

    init {
        orientation = VERTICAL
    }

    fun render(
        text: String,
        mode: Mode = Mode.DIFF,
    ) {
        removeAllViews()
        if (text.isBlank()) {
            addView(hint("没有内容"))
            return
        }
        // 先截到预算内：后面的 split 与逐文件建卡片都在这个上界之内进行。
        val trimmed = DiffBudget.trimText(text)
        val lines = trimmed.text.split('\n')
        val grouped = groupFiles(lines, mode)
        if (mode == Mode.DIFF) {
            // 卡片渲染按单卡上限截断（OCR medium）：统计数的是已加载全文，
            // 与实际渲染可能不一致，标注出来才不会误导。
            val renderCapped = grouped.groups.any { it.lines.size > FILE_CARD_LINE_LIMIT }
            addView(statLine(lines, grouped.kinds, trimmed.truncated, renderCapped))
        }
        // preamble（提交头等非 diff 组）不占文件卡预算（#777）：total 只数
        // diff --git 头，groups 却可能多一个前导组，按 take(visible) 切会
        // 静默丢掉最后一个真实文件组且 omitted=0 不提示。
        // 前导组改为分组阶段显式标记（OCR high）：原来拿 groups.size > total 猜，
        // 文件数超过 MAX_FILES 后 total 一直涨而 groups 被 cap，这个不等式永远
        // 不成立——真正的提交头会被当成文件卡渲染，还可能挤掉一张真实文件卡。
        val preamble = if (grouped.hasPreamble) grouped.groups.first() else null
        val fileGroups = if (grouped.hasPreamble) grouped.groups.drop(1) else grouped.groups
        val visible = DiffBudget.visibleFiles(grouped.total)
        preamble?.let { addView(fileCard(it)) }
        for (group in fileGroups.take(visible.visible)) addView(fileCard(group))
        val omitted = grouped.total - minOf(visible.visible, fileGroups.size)
        if (omitted > 0) addView(hint("还有 $omitted 个文件未渲染，先用文件列表查看"))
        if (trimmed.truncated) addView(hint("diff 过长，已截断显示"))
    }

    /** 分组结果：只保留前 [DiffBudget.MAX_FILES] 组内容，[total] 仍是真实文件数，
     * [hasPreamble] 显式标记第 0 组是否为无名前导组（提交头），
     * [kinds] 是整段 lines 的分类结果（OCR r1）：classify 一次，stat 与各卡片共用。 */
    private class Grouped(
        val groups: List<Group>,
        val total: Int,
        val hasPreamble: Boolean,
        val kinds: List<DiffLineKind>,
    )

    // ------------------------------------------------------------ 统计

    private fun statLine(
        lines: List<String>,
        kinds: List<DiffLineKind>,
        truncated: Boolean = false,
        renderCapped: Boolean = false,
    ): View {
        // 统计交给 DiffLines：它维护 hunk 状态，hunk 内的 ---/+++ 内容行不会被漏计（#499）。
        // 分类一次、两处复用（OCR r1）：kinds 由 render() 统一 classify 后同时喂给
        // stat 与各卡片着色，主线程不再对整段 diff 跑两遍 classify。
        val stat = DiffLines.stat(lines, kinds)
        val files = stat.files
        val added = stat.added
        val removed = stat.removed
        val summary =
            buildString {
                if (files > 0) append("$files 个文件 · ")
                append("+$added")
                append(" −$removed")
                // 截断时计数只覆盖已加载部分（OCR #821）：不标注会被当成全量。
                if (truncated) append("（统计仅含已加载部分）")
                // 单卡渲染按上限截断（OCR medium）：+/- 计数覆盖已加载全文，
                // 渲染出来的行可能更少，不标注会被当成全量。
                if (renderCapped) append("（单卡过长，渲染有截断）")
            }
        return TextView(activity).apply {
            text = summary
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(colorOf(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(margin + dp(4f), dp(2f), margin, dp(8f))
        }
    }

    // ------------------------------------------------------------ 分组

    /** 按 `diff --git` 切开；前面若有提交头之类的行，单独成一组。
     * 分类在入口处统一跑一遍（OCR r1）：conflict 分支无状态，diff 分支只在
     * `diff --git` 处重置 hunk 状态，而组的首行恰是 `diff --git`，切片后
     * 每组 kinds 与逐组单独 classify 的结果一致——渲染路径因此不再对
     * 每张卡片重跑 classify。 */
    private fun groupFiles(
        lines: List<String>,
        mode: Mode,
    ): Grouped {
        val kinds = DiffLines.classify(lines, conflict = mode == Mode.CONFLICT)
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
                    // 卡片数到上限后不再累积内容：后面的文件只计数，不保存行，也不建视图。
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
        // 交给 Group 的一律是副本：Group.lines 声明成 List，实际别名可变缓冲会被后续改动带跑。
        val groups = byName.map { (name, list) -> Group(name, list.toList(), kindsByName[name].orEmpty()) }.toMutableList()
        // 没有 diff 头的纯文本也会成一组，放在最前面；是否成组显式带回给调用方。
        // 只有真的有内容才算前导组（OCR medium）：diff 文本以空行开头时，
        // preamble 里是空串，isNotEmpty 会凭空渲染一张无名空卡片。
        val hasPreamble = preamble.any { it.isNotBlank() }
        if (hasPreamble) groups.add(0, Group("", preamble.toList(), preambleKinds.toList()))
        // total 只数 diff --git 头、前导组不占数；去掉 coerceAtLeast 兜底——
        // 前导组会让 groups.size 比 total 多 1，那行兜底把它算进 total，
        // 反而虚报出「还有 1 个文件未渲染」。
        return Grouped(groups, total, hasPreamble, kinds)
    }

    private fun fileCard(
        group: Group,
    ): View {
        val column =
            LinearLayout(activity).apply {
                orientation = VERTICAL
                setPadding(margin, dp(10f), margin, dp(12f))
            }
        if (group.name.isNotEmpty()) {
            column.addView(
                TextView(activity).apply {
                    text = group.name
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.MONOSPACE
                    setTextColor(colorOf(androidx.appcompat.R.attr.colorPrimary))
                    maxLines = 2
                },
            )
        }
        // 单文件过长时截断：一张卡片塞几千行只会卡住滚动。
        val shown =
            if (group.lines.size > FILE_CARD_LINE_LIMIT) group.lines.take(FILE_CARD_LINE_LIMIT) else group.lines
        column.addView(
            TextView(activity).apply {
                text = styled(shown, group.kinds)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setTextColor(colorOf(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(0, dp(6f), 0, 0)
                setLineSpacing(dp(1f).toFloat(), 1f)
            },
        )
        if (group.lines.size > FILE_CARD_LINE_LIMIT) {
            column.addView(
                TextView(activity).apply {
                    text = "（还有 ${group.lines.size - FILE_CARD_LINE_LIMIT} 行未显示）"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(colorOf(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    setPadding(0, dp(6f), 0, 0)
                },
            )
        }
        return card(column)
    }

    /** 与设置页卡片同形：底色 surfaceContainerLow、圆角 settings_card_corner、零描边零阴影。 */
    private fun card(content: View): MaterialCardView {
        val corner = resources.getDimension(R.dimen.settings_card_corner)
        return MaterialCardView(activity).apply {
            layoutParams =
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = margin
                    rightMargin = margin
                    bottomMargin = dp(8f)
                }
            setCardBackgroundColor(colorOf(com.google.android.material.R.attr.colorSurfaceContainerLow))
            cardElevation = 0f
            strokeWidth = 0
            radius = corner
            addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    // ------------------------------------------------------------ 着色

    private fun styled(
        lines: List<String>,
        kinds: List<DiffLineKind>,
    ): CharSequence {
        val variant = colorOf(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primary = colorOf(androidx.appcompat.R.attr.colorPrimary)
        val sb = SpannableStringBuilder()
        // 同色行复用同一个 span 实例（OCR medium）：一次渲染几千行会 new 出
        // 几千个 ForegroundColorSpan；SpannableStringBuilder 允许同一对象挂多个
        // 区间，颜色不变所以效果相同，省掉这批逐行分配。
        val greenSpan = ForegroundColorSpan(green)
        val redSpan = ForegroundColorSpan(red)
        val primarySpan = ForegroundColorSpan(primary)
        val variantSpan = ForegroundColorSpan(variant)
        // 分类由 render() 统一跑一遍后经 Group 传入（OCR r1）：单卡行数被
        // FILE_CARD_LINE_LIMIT 截断时取 kinds 的对应前缀，两份列表仍然等长。
        // 分类逻辑本身在 DiffLines（有单测）：hunk 内以 @@/+++/---/diff --git
        // 开头的内容行不再被误当成头部着色（#499）。
        lines.forEachIndexed { index, line ->
            val start = sb.length
            sb.append(line)
            val span =
                when (kinds[index]) {
                    DiffLineKind.CONFLICT_OURS -> redSpan
                    DiffLineKind.CONFLICT_THEIRS -> greenSpan
                    DiffLineKind.CONFLICT_SEPARATOR -> primarySpan
                    DiffLineKind.HUNK_HEADER -> primarySpan
                    DiffLineKind.FILE_HEADER -> variantSpan
                    DiffLineKind.ADDED -> greenSpan
                    DiffLineKind.REMOVED -> redSpan
                    DiffLineKind.CONTEXT -> null
                }
            if (span != null) {
                sb.setSpan(
                    span,
                    start,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            if (index != lines.lastIndex) sb.append('\n')
        }
        return sb
    }

    private fun hint(text: String): TextView =
        TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(colorOf(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(margin + dp(4f), dp(8f), margin, dp(8f))
        }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private fun colorOf(attr: Int): Int {
        val value = TypedValue()
        return if (activity.theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) ContextCompat.getColor(activity, value.resourceId) else value.data
        } else {
            0xFF808080.toInt()
        }
    }
}
