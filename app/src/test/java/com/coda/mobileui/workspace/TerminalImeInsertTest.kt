package com.coda.mobileui.workspace

import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.SetComposingTextCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终端 IME 文本还原必须是字面量处理（OCR critical：旧写法 `replaceFirst(old, "")`
 * 把输入法控制的文本当正则，含 `(` 等元字符会抛 PatternSyntaxException 崩溃）。
 */
class TerminalImeInsertTest {
    private val sentinel = " "

    @Test
    fun sentinelPrefixStripsOnlySentinel() {
        assertEquals("ls", imeInserted(sentinel, sentinel + "ls"))
        // 插入文本本身含空格也只去掉哨兵，不碰插入内容。
        assertEquals("a b c", imeInserted(sentinel, sentinel + "a b c"))
    }

    @Test
    fun regexMetacharactersInOldAreLiteralNotRegex() {
        // old 含不平衡的 `(`：正则引擎会抛 PatternSyntaxException，字面量移除则安全。
        val old = " ("
        // 新文本里没有旧串：原样返回新文本。
        assertEquals("x(", imeInserted(old, "x("))
        // 新文本里含旧串：只移除那段字面量。
        assertEquals("y", imeInserted(old, "y ("))
        assertEquals("b", imeInserted("a(", "a(b"))
    }

    @Test
    fun dotInOldDoesNotMatchArbitraryCharacter() {
        // 旧实现会把 "." 当通配符：replaceFirst(".", "") 会删掉第一个任意字符。
        val old = "a.b"
        val next = "axb"
        assertEquals(next, imeInserted(old, next))
    }

    @Test
    fun literalOldRemovalRemovesOnlyFirstOccurrence() {
        // 非哨兵前缀路径：把旧串从新文本里移除，其余内容（含后续相同片段）保留。
        assertEquals("x", imeInserted("ab", "abx"))
        assertEquals("x", imeInserted("ab", "xab"))
        assertEquals("cab", imeInserted("ab", "abcab"))
    }

    @Test
    fun emptyOldReturnsTextUnchanged() {
        assertEquals("x", imeInserted("", "x"))
        // 哨兵前缀仍按哨兵语义剥离（与 old 无关）。
        assertEquals("x", imeInserted("", sentinel + "x"))
    }

    @Test
    fun sourceNoLongerUsesReplaceFirstForImeText() {
        val dir = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var root: java.io.File? = dir
        while (root != null && !java.io.File(root, "app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt").isFile) {
            root = root.parentFile
        }
        val src = java.io.File(root!!, "app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt").readText()
        val code = src.lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
        assertFalse(code.contains("replaceFirst("))
        assertTrue(code.contains("imeInserted("))
    }

    @Test
    fun pasteBackspaceAndCompositionUseTheResetCaret() {
        var value = imeSentinelValue()
        val commits = mutableListOf<String>()
        var backspaces = 0
        val processor = EditProcessor()

        fun edit(command: EditCommand) {
            processor.reset(value, null)
            val next = processor.apply(listOf(command))
            value = handleTerminalImeEdit(value, next, { backspaces++ }, { commits += it })
        }

        edit(CommitTextCommand("echo hi", 1))
        assertEquals(listOf("echo hi"), commits)
        edit(DeleteSurroundingTextCommand(1, 0))
        assertEquals(1, backspaces)
        edit(SetComposingTextCommand("nihao", 1))
        assertEquals(listOf("echo hi"), commits)
        edit(CommitTextCommand("你好", 1))
        assertEquals(listOf("echo hi", "你好"), commits)
        assertEquals(1, backspaces)
        assertEquals(sentinel, value.text)
        assertEquals(1, value.selection.start)
        assertEquals(1, value.selection.end)
    }
}
