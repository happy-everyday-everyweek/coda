package com.coda.mobileui.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/** 即时渲染的文本上限：超过后只显示纯文本，避免每次按键都整篇重扫。 */
private const val MAX_RENDER_CHARS = 8_000

/** 语法标记的相对字号（与旧 MarkdownEditText.markScale 一致）。 */
private const val MARK_SCALE = 0.62f

/** 语法标记透明度 0-255（与旧 MarkdownEditText.markAlpha 一致，96/255 ≈ 0.376）。 */
private const val MARK_ALPHA = 96

/** 引用正文颜色（旧 MarkdownSpans.QUOTE_FG）。 */
private val QUOTE_FG = Color(0xFF8A8A8A)

/** 行内代码与围栏代码的淡底色（旧 MarkdownSpans.CODE_BG = 0x22888888）。 */
private val CODE_BG = Color(0x22888888)

/** 一行里的一个 Markdown 片段：只描述样式，不改文本。 */
internal enum class MarkKind {
    /** 普通文本。 */
    PLAIN,

    /** 语法标记（**、#、反引号…）：缩小 + 降透明度，字符保留。 */
    MARK,

    /** 粗体。 */
    BOLD,

    /** 粗斜体。 */
    BOLD_ITALIC,

    /** 斜体。 */
    ITALIC,

    /** 删除线。 */
    STRIKE,

    /** 链接文字。 */
    LINK,

    /** 行内代码（等宽 + 淡底色）。 */
    MONO,

    /** 引用正文（变灰）。 */
    QUOTE,

    /** 标题正文（加粗 + 放大）。 */
    HEADING,
}

/** 一个片段：起点、终点（半开区间，按字符下标）与样式种类。 */
internal data class MarkSpan(
    val start: Int,
    val end: Int,
    val kind: MarkKind,
    val headingLevel: Int = 0,
)

/**
 * 即时渲染的 Markdown 输入框（Compose 版，对应旧 MarkdownEditText）。
 *
 * 设计取向参考 Nomo（github.com/nomo-md/nomo）：边写边看到最终形态，不在「源码」和
 * 「预览」之间切换。这里只给文字套样式、不改文本：框里的字和发送出去的字符串逐字节
 * 相同，永远是原始 Markdown。因此输入法组词不受影响、光标由系统维护、复制粘贴拿到的是
 * 干净的 Markdown 而不是带星号的富文本。
 *
 * 语法标记（`**`、`#`、反引号）不删除，只弱化：缩到 62% 字号、透明度降到 96/255。
 * 删标记就要改文本，改文本就会崩光标位置，这条不能破。
 *
 * [renderEnabled] 为 false 时退化成普通输入框；文本超过 [MAX_RENDER_CHARS] 时只显示纯文本
 * （避免每次按键整篇重扫，与旧实现相同）。用 TextFieldValue 版本承接输入，避免
 * 「外部 value 更新 + 输入法组词」时把光标重置到末尾。
 */
@Composable
@Suppress("FunctionName")
fun MarkdownEditor(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    renderEnabled: Boolean = true,
    selectionEndTick: Int = 0,
) {
    val scheme = MaterialTheme.colorScheme
    val textStyle =
        TextStyle(
            color = scheme.onSurface,
            fontSize = 16.sp,
            lineHeight = 22.sp,
        )
    // 视觉转换必须按 BasicTextField 传进来的当前文本渲染：不能在组合里先按外部 value
    // 算好再塞进去（按键当帧 fieldValue.text 已变而外部 value 还没重组，文本与
    // OffsetMapping 会对不上）。
    val transform =
        remember(renderEnabled, scheme.onSurface) {
            MarkdownVisualTransformation { text ->
                markdownAnnotated(
                    text = text,
                    renderEnabled = renderEnabled,
                    baseStyle = textStyle,
                )
            }
        }
    // 输入状态自己持有 TextFieldValue：外部 value 变化时只同步文本并夹住选区，
    // 不重置光标（否则每敲一个字光标都会跳回开头/末尾，输入法组词也会被打断）。
    var fieldValue by remember { mutableStateOf(TextFieldValue(value)) }
    if (fieldValue.text != value) {
        val start = fieldValue.selection.start.coerceIn(0, value.length)
        val end = fieldValue.selection.end.coerceIn(0, value.length)
        // 外部替换（草稿恢复/重新载入/清空）时旧 composition 区间可能落在新文本之外，
        // 必须一并清掉，否则输入法组词状态会越界（OCR medium）。
        fieldValue = fieldValue.copy(text = value, selection = TextRange(start, end), composition = null)
    }
    // 程序化回填（如首次载入磁盘正文）后把光标放到末尾，与旧 EditText 的
    // setSelection(text.length) 一致；普通输入只同步文本、不重置光标。
    // 用单调递增的 tick 触发，而不是 value 变化，避免外部同步文本时抢走用户光标。
    if (selectionEndTick != 0) {
        val target = selectionEndTick
        LaunchedEffect(target) {
            fieldValue = fieldValue.copy(selection = TextRange(fieldValue.text.length))
        }
    }
    BasicTextField(
        value = fieldValue,
        onValueChange = { next ->
            // 与本地上一帧文本比（不是与已组合的 [value] 比）：同一帧内连续两次输入事件时
            // value 还是旧值，比 value 会把第二次输入吞掉、随后又被重组回滚。
            val prev = fieldValue.text
            fieldValue = next
            if (next.text != prev) onValueChange(next.text)
        },
        modifier = modifier.fillMaxWidth(),
        textStyle = textStyle,
        visualTransformation = transform,
        cursorBrush = SolidColor(scheme.primary),
        decorationBox = { innerTextField -> innerTextField() },
    )
}

/**
 * 把 Markdown 文本渲染成带样式的 [AnnotatedString]（纯逻辑，便于单测）。
 *
 * 与旧 MarkdownSpans.apply 同口径：语法标记弱化（缩小 + 降透明）而不删除；
 * 粗体/斜体/粗斜体/删除线/链接/行内代码/围栏代码/引用/标题按规则上样式。
 * 返回的文本内容与输入逐字相同。
 */
internal fun markdownAnnotated(
    text: String,
    renderEnabled: Boolean,
    baseStyle: TextStyle,
): AnnotatedString {
    if (!renderEnabled || text.isEmpty() || text.length > MAX_RENDER_CHARS) {
        return AnnotatedString(text)
    }
    // 快速路径：一个 Markdown 语法字符都没有就直接返回（日常短消息大多如此）。
    if (!hasMarkdownMarkup(text)) return AnnotatedString(text)
    val spans = markdownSpans(text)
    if (spans.isEmpty()) return AnnotatedString(text)
    val baseSize = baseStyle.fontSize.takeIf { it != TextUnit.Unspecified } ?: 16.sp
    val baseColor = baseStyle.color
    return buildAnnotatedString {
        append(text)
        for (span in spans) {
            val start = span.start.coerceIn(0, text.length)
            val end = span.end.coerceIn(0, text.length)
            if (end <= start) continue
            addStyle(spanStyleFor(span, baseSize, baseColor), start, end)
        }
    }
}

/** 把片段样式映射成 Compose 的 SpanStyle。 */
private fun spanStyleFor(
    span: MarkSpan,
    baseSize: androidx.compose.ui.unit.TextUnit,
    baseColor: Color,
): SpanStyle =
    when (span.kind) {
        MarkKind.PLAIN -> {
            SpanStyle()
        }

        // 语法标记：缩小 + 降透明度，字符保留（透明度作用在基础文字色上）
        MarkKind.MARK -> {
            SpanStyle(
                fontSize = baseSize * MARK_SCALE,
                color = if (baseColor != Color.Unspecified) baseColor.copy(alpha = MARK_ALPHA / 255f) else Color.Unspecified,
            )
        }

        MarkKind.BOLD -> {
            SpanStyle(fontWeight = FontWeight.Bold)
        }

        MarkKind.BOLD_ITALIC -> {
            SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
        }

        MarkKind.ITALIC -> {
            SpanStyle(fontStyle = FontStyle.Italic)
        }

        MarkKind.STRIKE -> {
            SpanStyle(textDecoration = TextDecoration.LineThrough)
        }

        MarkKind.LINK -> {
            SpanStyle(textDecoration = TextDecoration.Underline)
        }

        // 等宽 + 淡底色，用于行内代码与围栏代码
        MarkKind.MONO -> {
            SpanStyle(fontFamily = FontFamily.Monospace, background = CODE_BG)
        }

        MarkKind.QUOTE -> {
            SpanStyle(color = QUOTE_FG)
        }

        MarkKind.HEADING -> {
            SpanStyle(
                fontWeight = FontWeight.Bold,
                fontSize = baseSize * headingScale(span.headingLevel),
            )
        }
    }

/** 标题放大倍数（与旧 MarkdownSpans.headingScale 一致）。 */
private fun headingScale(level: Int): Float =
    when (level) {
        1 -> 1.42f
        2 -> 1.28f
        3 -> 1.16f
        else -> 1.08f
    }

// ---------- 解析规则（与旧 MarkdownSpans 的正则一致） ----------

private val FENCE = Regex("^\\s*(`{3,}|~{3,})")
private val HEADING = Regex("^(#{1,6})\\s")
private val QUOTE = Regex("^\\s*>\\s?")
private val BULLET = Regex("^\\s*[-*+]\\s")
private val ORDERED = Regex("^\\s*\\d+\\.\\s")
private val HR = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val INLINE_CODE = Regex("`([^`\\n]+)`")
private val TRIPLE = Regex("(?<!\\\\)\\*\\*\\*([^*\\n]+)\\*\\*\\*")
private val BOLD = Regex("(?<!\\\\)\\*\\*([^*\\n]+)\\*\\*|(?<!\\w)(?<!\\\\)__([^_\\n]+)__(?!\\w)")
private val ITALIC =
    Regex(
        "(?<![*_\\w])(?<!\\\\)\\*([^*\\n]+)\\*(?![_*\\w])|" +
            "(?<![*_\\w])(?<!\\\\)_([^_\\n]+)_(?![_*\\w])",
    )
private val STRIKE = Regex("~~([^~\\n]+)~~")
private val LINK = Regex("\\[([^\\]\\n]*)\\]\\(([^)\\n]*)\\)")

/**
 * 计算 Markdown 的样式片段（不修改文本）。
 *
 * 与旧 MarkdownSpans.apply 同口径：行内代码优先，强调类与代码区间「相交」即跳过；
 * 围栏代码块区间只算一次；三处修正见旧实现注释（转义、三重强调、代码相交）。
 */
internal fun markdownSpans(src: String): List<MarkSpan> {
    if (src.isEmpty()) return emptyList()
    val out = mutableListOf<MarkSpan>()
    // 代码块区间只算一次：块级与行内都要用。
    val codeRanges = mergeRanges(fencedCodeRanges(src))
    applyMarkdownBlocks(src, codeRanges, out)

    fun intersectsAny(
        ranges: List<IntRange>,
        s: Int,
        e: Int,
    ): Boolean {
        var lo = 0
        var hi = ranges.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (ranges[mid].last >= s) {
                idx = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (idx < 0) return false
        return ranges[idx].first <= e
    }

    fun inCode(
        s: Int,
        e: Int,
    ) = intersectsAny(codeRanges, s, e)

    val inlineList = mutableListOf<IntRange>()

    // 行内代码优先：后面的规则跳过这些区间，否则代码里的 ** 会被当成粗体。
    for (m in INLINE_CODE.findAll(src)) {
        if (inCode(m.range.first, m.range.last)) continue
        val bodyStart = m.range.first + 1
        val bodyEnd = m.range.last
        if (bodyEnd <= bodyStart) continue
        out += MarkSpan(bodyStart, bodyEnd, MarkKind.MONO)
        out += MarkSpan(m.range.first, bodyStart, MarkKind.MARK)
        out += MarkSpan(bodyEnd, m.range.last + 1, MarkKind.MARK)
        inlineList.add(m.range)
    }

    fun overlaps(
        s: Int,
        e: Int,
    ) = intersectsAny(codeRanges, s, e) || intersectsAny(inlineList, s, e)

    val tripleRanges = mutableListOf<IntRange>()
    for (m in TRIPLE.findAll(src)) {
        if (overlaps(m.range.first, m.range.last)) continue
        val body = m.groups[1] ?: continue
        out += MarkSpan(body.range.first, body.range.last + 1, MarkKind.BOLD_ITALIC)
        markPair(m, body, out)
        tripleRanges += m.range
    }

    for (m in STRIKE.findAll(src)) {
        if (overlaps(m.range.first, m.range.last)) continue
        val body = m.groups[1] ?: continue
        out += MarkSpan(body.range.first, body.range.last + 1, MarkKind.STRIKE)
        markPair(m, body, out)
    }

    for (m in BOLD.findAll(src)) {
        if (overlaps(m.range.first, m.range.last)) continue
        if (tripleRanges.any { m.range.first in it }) continue
        val body = m.groups[1] ?: m.groups[2] ?: continue
        out += MarkSpan(body.range.first, body.range.last + 1, MarkKind.BOLD)
        markPair(m, body, out)
    }

    for (m in ITALIC.findAll(src)) {
        if (overlaps(m.range.first, m.range.last)) continue
        if (tripleRanges.any { m.range.first in it }) continue
        val body = m.groups[1] ?: m.groups[2] ?: continue
        out += MarkSpan(body.range.first, body.range.last + 1, MarkKind.ITALIC)
        markPair(m, body, out)
    }

    for (m in LINK.findAll(src)) {
        if (overlaps(m.range.first, m.range.last)) continue
        val label = m.groups[1] ?: continue
        if (m.groups[2] == null) continue
        // 链接文字正常显示，方括号与 (url) 弱化，文字加下划线。
        out += MarkSpan(m.range.first, label.range.first, MarkKind.MARK)
        out += MarkSpan(label.range.last + 1, m.range.last + 1, MarkKind.MARK)
        out += MarkSpan(label.range.first, label.range.last + 1, MarkKind.LINK)
    }
    return out.sortedBy { it.start }
}

/** 块级语法：标题、引用、列表、分隔线、围栏。 */
private fun applyMarkdownBlocks(
    src: String,
    codeRanges: List<IntRange>,
    out: MutableList<MarkSpan>,
) {
    fun inBlock(s: Int) = codeRanges.any { s >= it.first && s <= it.last }

    var offset = 0
    for (line in src.split('\n')) {
        val lineStart = offset
        val lineEnd = offset + line.length
        offset = lineEnd + 1
        if (line.isEmpty()) continue

        // 围栏行与块内每行都在 codeRanges 内，统一按代码处理。
        if (inBlock(lineStart)) {
            if (lineEnd > lineStart) {
                if (FENCE.containsMatchIn(line)) {
                    out += MarkSpan(lineStart, lineEnd, MarkKind.MARK)
                } else {
                    out += MarkSpan(lineStart, lineEnd, MarkKind.MONO)
                }
            }
            continue
        }

        if (HR.containsMatchIn(line)) {
            out += MarkSpan(lineStart, lineEnd, MarkKind.MARK)
            continue
        }

        val heading = HEADING.find(line)
        if (heading != null) {
            val bodyStart = lineStart + heading.value.length
            val level = heading.groupValues[1].length
            if (lineEnd > bodyStart) {
                out += MarkSpan(bodyStart, lineEnd, MarkKind.HEADING, headingLevel = level)
            }
            out += MarkSpan(lineStart, bodyStart, MarkKind.MARK)
            continue
        }

        val quote = QUOTE.find(line)
        if (quote != null) {
            val bodyStart = lineStart + quote.value.length
            if (lineEnd > bodyStart) {
                out += MarkSpan(bodyStart, lineEnd, MarkKind.QUOTE)
            }
            out += MarkSpan(lineStart, bodyStart, MarkKind.MARK)
            continue
        }

        val bullet = BULLET.find(line)
        if (bullet != null) {
            out += MarkSpan(lineStart, lineStart + bullet.value.length, MarkKind.MARK)
            continue
        }

        val ordered = ORDERED.find(line)
        if (ordered != null) {
            out += MarkSpan(lineStart, lineStart + ordered.value.length, MarkKind.MARK)
        }
    }
}

/** 把成对标记（如 `**`）的两侧弱化。 */
private fun markPair(
    whole: MatchResult,
    body: MatchGroup,
    out: MutableList<MarkSpan>,
) {
    val bodyStart = body.range.first
    val bodyEnd = body.range.last + 1
    if (bodyStart > whole.range.first) {
        out += MarkSpan(whole.range.first, bodyStart, MarkKind.MARK)
    }
    if (whole.range.last + 1 > bodyEnd) {
        out += MarkSpan(bodyEnd, whole.range.last + 1, MarkKind.MARK)
    }
}

/**
 * 是否含有任何 Markdown 语法字符。
 *
 * 用单次遍历判断，比跑十几条正则便宜得多。全部语法都要依赖这些字符中的至少一个。
 */
private fun hasMarkdownMarkup(src: String): Boolean {
    var prev = ' '
    for (ch in src) {
        when (ch) {
            '`', '*', '_', '~', '#', '>', '-', '[', '\\', '+' -> return true

            // 有序列表的标记是「数字 + 点」（^\s*\d+\.\s）：裸点几乎每段散文都有，
            // 只有紧跟数字的点才算（OCR #826）。
            '.' -> if (prev.isDigit()) return true
        }
        prev = ch
    }
    return false
}

/**
 * 所有围栏代码块覆盖的字符范围；未闭合的算到文末。
 *
 * 开/合必须同一字符、且长度不少于开始围栏，闭合围栏后面只能有空白：
 * 否则 `~~~` 会错误闭合 ``` 块、行尾有内容的行也算围栏（CommonMark 的要求）。
 */
private fun fencedCodeRanges(src: String): List<IntRange> {
    val out = mutableListOf<IntRange>()
    var open = -1
    var openChar = ' '
    var openLen = 0
    var offset = 0
    for (line in src.split('\n')) {
        val lineEnd = offset + line.length
        val fence = FENCE.find(line)
        if (fence != null) {
            val token = fence.value.trimStart()
            val ch = token[0]
            val len = token.length
            if (open < 0) {
                open = offset
                openChar = ch
                openLen = len
            } else if (ch == openChar && len >= openLen && line.substring(fence.range.last + 1).isBlank()) {
                out.add(open..lineEnd)
                open = -1
            }
        }
        offset = lineEnd + 1
    }
    if (open >= 0) out.add(open..src.length - 1)
    return out
}

/** 合并有序区间列表里相邻/重叠的成员，供二分查找使用；空列表直接返回。 */
private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
    if (ranges.isEmpty()) return ranges
    val out = mutableListOf<IntRange>()
    for (r in ranges) {
        val last = out.lastOrNull()
        if (last != null && r.first <= last.last + 1) {
            out[out.lastIndex] = IntRange(last.first, maxOf(last.last, r.last))
        } else {
            out.add(r)
        }
    }
    return out
}

/**
 * 视觉转换：把纯文本渲染成 [MarkdownEditor] 算好的带样式文本（内容不变）。
 * 注：视觉转换是「显示层」的变换，内容与输入文本逐字相同，因此光标与组词不受影响。
 */
internal class MarkdownVisualTransformation(
    private val render: (String) -> AnnotatedString,
) : androidx.compose.ui.text.input.VisualTransformation {
    private var lastText: String? = null
    private var lastStyled: AnnotatedString? = null

    override fun filter(text: AnnotatedString): androidx.compose.ui.text.input.TransformedText {
        val raw = text.text
        val styled =
            if (raw == lastText) {
                lastStyled!!
            } else {
                render(raw).also {
                    lastText = raw
                    lastStyled = it
                }
            }
        return androidx.compose.ui.text.input
            .TransformedText(styled, androidx.compose.ui.text.input.OffsetMapping.Identity)
    }
}
