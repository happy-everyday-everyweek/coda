package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 光标行列与逻辑行数的统计（#514）。
 *
 * 状态栏按 `\n` 数算逻辑行，不能用 EditText.lineCount（那是自动换行后的视觉行）。
 * 抽成纯函数后，边界（空文本、光标在换行符上、末尾换行）都能直接断言。
 */
class CaretPositionTest {
    @Test
    fun emptyTextIsLineOneColumnOne() {
        val p = CaretPosition.of("", 0)
        assertEquals(1, p.line)
        assertEquals(1, p.column)
        assertEquals(1, p.totalLines)
    }

    @Test
    fun singleLineNoNewline() {
        val p = CaretPosition.of("hello", 3)
        assertEquals(1, p.line)
        assertEquals(4, p.column)
        assertEquals(1, p.totalLines)
    }

    @Test
    fun caretAfterNewlineStartsNextLine() {
        val p = CaretPosition.of("ab\ncd", 3)
        assertEquals(2, p.line)
        assertEquals(1, p.column)
        assertEquals(2, p.totalLines)
    }

    @Test
    fun caretRightBeforeNewlineStaysOnCurrentLine() {
        val p = CaretPosition.of("ab\ncd", 2)
        assertEquals(1, p.line)
        assertEquals(3, p.column)
    }

    @Test
    fun trailingNewlineCountsAsAnExtraLine() {
        // 与「转到行」的口径一致：末尾换行后还有一个空行。
        assertEquals(2, CaretPosition.of("ab\n", 0).totalLines)
        // 光标落在末尾换行之后，就是那个空行的行首。
        assertEquals(2, CaretPosition.of("ab\n", 3).line)
        assertEquals(1, CaretPosition.of("ab\n", 3).column)
    }

    @Test
    fun multipleLines() {
        val text = "a\nbb\nccc\nd"
        val p = CaretPosition.of(text, 7)
        assertEquals(3, p.line)
        assertEquals(3, p.column)
        assertEquals(4, p.totalLines)
    }

    @Test
    fun negativeCaretIsClamped() {
        val p = CaretPosition.of("abc", -5)
        assertEquals(1, p.line)
        assertEquals(1, p.column)
    }

    @Test
    fun caretBeyondLengthIsClamped() {
        val p = CaretPosition.of("abc", 999)
        assertEquals(1, p.line)
        assertEquals(4, p.column)
    }

    @Test
    fun consecutiveNewlinesCountEachLine() {
        val p = CaretPosition.of("\n\n\n", 2)
        assertEquals(3, p.line)
        assertEquals(1, p.column)
        assertEquals(4, p.totalLines)
    }

    @Test
    fun crlfCountsLogicalLinesByNewline() {
        // 只按 \n 计：与 gotoLine 保持同一口径，列号里会含 \r，这是既有行为。
        val p = CaretPosition.of("a\r\nb", 3)
        assertEquals(2, p.line)
        assertEquals(1, p.column)
        assertEquals(2, p.totalLines)
    }

    /** 计字符访问次数而非耗时，避免机器/CI 的负载影响性能回归判定。 */
    private class CountedText(
        private val value: String,
    ) : CharSequence by value {
        var reads = 0

        override fun get(index: Int): Char {
            reads++
            return value[index]
        }
    }

    @Test
    fun tenThousandLineIndexDoesNotReadTextOnSelectionOrRescanUnchangedLinesOnEdit() {
        val original = "    😀\r\n".repeat(9999) + "end"
        val counted = CountedText(original)
        val index = EditorLineIndex(counted, trackIndent = true)
        assertEquals(4, index.maxIndent)
        counted.reads = 0
        repeat(10_000) { i ->
            val offset = index.startOf(i + 1)
            assertEquals(CaretPosition(i + 1, 1, 10_000), index.position(offset))
            assertEquals(CaretPosition(10_000, 4, 10_000), index.position(original.length))
        }
        assertEquals(0, counted.reads)
        val offset = index.startOf(5000)
        val edited = CountedText(original.replaceRange(offset, offset, "\t\tmore\n"))
        index.update(offset, offset, edited)
        assertTrue("one changed line: ${edited.reads}", edited.reads < 50)
        assertEquals(8, index.maxIndent)
        assertEquals(CaretPosition(10_001, 4, 10_001), index.position(edited.length))
        index.update(offset, offset + 7, counted)
        assertTrue("joining lines: ${counted.reads}", counted.reads < 50)
        assertEquals(4, index.maxIndent)
        assertEquals(CaretPosition(10_000, 4, 10_000), index.position(original.length))
    }

    @Test
    fun incrementalLineSplicesAgreeWithReferenceForCrLfSurrogatesAndArbitraryReplacements() {
        var text = "\r\n😀\n\nend\r"
        val index = EditorLineIndex(text)
        val random = kotlin.random.Random(1136)
        repeat(300) {
            for (caret in -1..text.length + 1) {
                assertEquals(CaretPosition.of(text, caret), index.position(caret))
            }
            val start = random.nextInt(text.length + 1)
            val end = random.nextInt(start, text.length + 1)
            val inserted = listOf("", "a", "\n", "\n\r\n", "😀\n", " x\n\n y", "\r").random(random)
            text = text.replaceRange(start, end, inserted)
            index.update(start, end, text)
        }
    }

    @Test
    fun gutterVisitsOnlyVisibleVisualRowsAndSkipsWrapContinuations() {
        val index = EditorLineIndex("abc\n".repeat(10_000))
        val labels = mutableListOf<Pair<Int, Int>>()
        val visited = mutableListOf<Int>()
        // 每个逻辑行占两行；视口正好从续行开始，末尾还有一个空行。
        index.forEachVisibleNumber(
            first = 19_995,
            last = 20_000,
            lineStart = { visual ->
                visited.add(visual)
                visual * 2
            },
        ) { visual, number -> labels.add(visual to number) }
        assertEquals((19_995..20_000).toList(), visited)
        assertEquals(listOf(19_996 to 9999, 19_998 to 10_000, 20_000 to 10_001), labels)
    }
}
