package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import com.coda.mobileui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * MarkdownEditor 的视觉转换一致性（#1136 OCR high）：
 * filter 必须按 BasicTextField 传进来的当前文本渲染，而不是返回外部缓存的旧 styled；
 * 且输出文本与输入逐字相同（Identity 映射成立的唯一前提）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class MarkdownEditorTest {
    private val baseStyle =
        TextStyle(
            fontSize =
                androidx.compose.ui.unit
                    .TextUnit(16f, androidx.compose.ui.unit.TextUnitType.Sp),
        )

    private fun renderEnabled(renderEnabled: Boolean = true): MarkdownVisualTransformation =
        MarkdownVisualTransformation { text ->
            markdownAnnotated(
                text = text,
                renderEnabled = renderEnabled,
                baseStyle = baseStyle,
            )
        }

    private fun filter(
        t: MarkdownVisualTransformation,
        text: String,
    ): TransformedText = t.filter(AnnotatedString(text))

    @Test
    fun `filter renders the text passed in not a stale cached value`() {
        val t = renderEnabled()
        // 连续快速输入：每次 filter 收到的都是当前文本，结果必须跟着变（不是缓存旧值）。
        val a = filter(t, "a")
        assertEquals("a", a.text.text)
        val ab = filter(t, "ab")
        assertEquals("ab", ab.text.text)
        val bold = filter(t, "**bo**")
        assertEquals("**bo**", bold.text.text)
        assertNotEquals("不同输入必须产出不同结果", a.text, bold.text)
        // 回到旧文本也要正确（缓存键是文本内容）。
        val again = filter(t, "a")
        assertEquals("a", again.text.text)
    }

    @Test
    fun `transformed text always has the same length as input so identity mapping stays valid`() {
        val t = renderEnabled()
        val inputs =
            listOf(
                "",
                "a",
                "**bold**",
                "`code`",
                "a *italic* b ~~del~~ [link](https://example.com)",
                "# heading\n\n> quote\n\n```kotlin\nval x = 1\n```",
                "中文 **粗体** 混排",
                // IME 组词中：Compose 会把正在组词的区间以 underline 等 span 形式传给 filter，
                // 文本本身可能带未成词的前缀；转换不能改动文本长度。
                "nihao",
                "ni'hao'ma",
            )
        for (input in inputs) {
            val out = t.filter(AnnotatedString(input, spanStyles = emptyList())).text
            assertEquals("输出文本必须与输入逐字相同：$input", input, out.text)
            assertTrue("Identity 映射要求文本长度不变：$input", out.length == input.length)
        }
        // 带 composition 样式的 AnnotatedString（IME 组词区间）：同样只取文本并保持长度。
        val composing =
            AnnotatedString(
                text = "hello wrold",
                spanStyles =
                    listOf(
                        AnnotatedString.Range(
                            androidx.compose.ui.text
                                .SpanStyle(),
                            6,
                            11,
                        ),
                    ),
            )
        val out = t.filter(composing).text
        assertEquals("hello wrold", out.text)
        assertEquals(composing.length, out.length)
    }

    @Test
    fun `identity offset mapping is valid for the transformed text`() {
        val t = renderEnabled()
        for (input in listOf("", "**a**", "`x` *y*")) {
            val transformed = filter(t, input)
            for (i in 0..input.length) {
                assertEquals(i, transformed.offsetMapping.originalToTransformed(i))
                assertEquals(i, transformed.offsetMapping.transformedToOriginal(i))
            }
        }
        assertEquals(OffsetMapping.Identity.originalToTransformed(3), 3)
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun slashCompletionMovesCaretAfterTheTrailingSpace() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val state = host.ui
        composeRule.setContent {
            MarkdownEditor(
                value = state.input,
                onValueChange = { state.input = it },
                selectionEndTick = state.inputSelectionEndTick,
            )
        }
        val node = composeRule.onNode(hasSetTextAction())
        node.performTextInput("/he")
        composeRule.runOnIdle { host.insertSlashCommand("help") }
        composeRule.waitForIdle()
        node.performTextInput("arg")
        composeRule.runOnIdle { assertEquals("/help arg", state.input) }
    }

    @Test
    fun `rapid typing updates displayed text without losing characters`() {
        var latest = ""
        composeRule.setContent {
            var value by remember { mutableStateOf("") }
            Column {
                MarkdownEditor(
                    value = value,
                    onValueChange = {
                        value = it
                        latest = it
                    },
                )
            }
        }
        val node = composeRule.onNode(hasSetTextAction())
        node.performTextInput("**bo")
        node.performTextInput("ld**")
        composeRule.waitForIdle()
        assertEquals("**bold**", latest)
        // 显示层文本（语义里的 EditableText）应与输入一致。
        val texts = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().config
        assertTrue(
            "编辑器显示文本应包含完整输入",
            texts.toString().contains("**bold**"),
        )
    }
}
