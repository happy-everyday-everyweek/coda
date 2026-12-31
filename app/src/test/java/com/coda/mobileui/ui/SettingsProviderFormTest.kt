package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import com.coda.mobileui.ProviderFormFields
import com.coda.mobileui.ProviderFormState
import com.coda.mobileui.R
import com.coda.mobileui.core.ProviderStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class SettingsProviderFormTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val fake = "fake-only-1234"
    private val provider =
        ProviderStore.Provider(
            id = "local",
            name = "Local",
            apiType = "openai-chat-completions",
            baseUrl = "https://example.invalid/v1",
            apiKey = fake,
            models = mutableListOf("model"),
        )
    private var writes = 0
    private var tests = 0
    private var canSave = true
    private lateinit var state: ProviderFormState

    private fun show(
        existing: ProviderStore.Provider? = provider,
        kind: ProviderStore.ProviderKind = ProviderStore.ProviderKind.LLM,
    ): ComposeCodaSheet {
        // ComponentActivity 在 setContent 时才会向 decor 上的浮层提供 LifecycleOwner。
        compose.setContent { }
        state = ProviderFormState(existing, provider.apiType, kind)

        fun submit() =
            state.submit { _ ->
                writes++
                canSave
            }
        val sheet =
            ComposeCodaSheet(compose.activity)
                .title("供应商")
                .content {
                    ProviderFormFields(
                        state = state,
                        onTypeClick = {},
                        onSaveAndTest = { if (submit() != null) tests++ },
                    )
                }.primaryAction(compose.activity.getString(R.string.provider_save)) { if (submit() != null) it.dismiss() }
        sheet.show()
        compose.waitForIdle()
        return sheet
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label, substring = true))

    private fun assertMasked() {
        val key = field("API Key").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        val text = key.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("•".repeat(fake.length), text)
        compose.onNodeWithContentDescription("显示 API Key").assertExists()
        compose.onNodeWithContentDescription(fake, substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun prefilledKeyIsMaskedAndRehidesAfterToggleFocusLossAndBackground() {
        show()
        assertMasked()

        fun reveal() {
            compose.onNodeWithContentDescription("显示 API Key").performScrollTo().performClick()
            compose.onNodeWithContentDescription("隐藏 API Key").assertExists()
            assertEquals(fake, field("API Key").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
        reveal()
        compose.onNodeWithContentDescription("隐藏 API Key").performClick()
        assertMasked()
        reveal()
        field("显示名称").performScrollTo().performClick().assertIsFocused()
        assertMasked()
        reveal()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertMasked()
    }

    @Test
    fun saveFocusesFirstInvalidFieldAndKeepsDraftUntilCorrected() {
        val sheet = show(existing = null)
        val save = compose.onNodeWithText("保存")
        save.performClick()
        assertTrue(sheet.isShowing)
        field("供应商 ID").assertIsFocused().assertIsDisplayed().assert(error("请输入供应商 ID"))
        field("模型名").assert(error("请至少输入一个模型名"))
        field("供应商 ID").performTextReplacement("local")
        compose.onNodeWithText("请输入供应商 ID").assertDoesNotExist()
        save.performClick()
        field("模型名").assertIsFocused().assertIsDisplayed().performTextReplacement("example")
        for (bad in listOf("", "0", "-1", "bad", "2147483648")) {
            field("上下文窗口").performTextReplacement(bad)
            save.performClick()
            field("上下文窗口").assertIsFocused().assertIsDisplayed().assert(error("请输入 1 到 2147483647 之间的整数"))
            assertTrue(sheet.isShowing)
        }
        assertEquals(0, writes)
        field("上下文窗口").performTextReplacement("4096")
        save.performClick()
        compose.waitForIdle()
        assertEquals(1, writes)
        assertFalse(sheet.isShowing)
    }

    @Test
    fun saveAndTestDoesNotProceedWhenValidationOrPersistenceFails() {
        val sheet = show(provider.copy(kind = ProviderStore.ProviderKind.ASR, models = mutableListOf()))
        val test = compose.onNodeWithText("保存并测试")
        test.performScrollTo().performClick()
        field("转写模型名").assertIsFocused().assertIsDisplayed().assert(error("请至少输入一个模型名"))
        assertEquals(0, writes)
        field("转写模型名").performTextReplacement("asr")
        canSave = false
        test.performScrollTo().performClick()
        assertEquals(1, writes)
        assertEquals(0, tests)
        field("转写模型名").assertIsFocused().assertIsDisplayed().assert(error("无法保存供应商配置，请检查存储空间或配置文件后重试"))
        assertTrue(sheet.isShowing)
        assertMasked()
        canSave = true
        test.performScrollTo().performClick()
        assertEquals(1, tests)
    }

    @Test
    fun testFailureReturnsToMaskedKeyWithSafeInlineError() {
        val sheet = show(provider.copy(kind = ProviderStore.ProviderKind.ASR))
        compose.onNodeWithText("保存并测试").performScrollTo().performClick()
        compose.runOnIdle { state.markTestFailed() }
        val failure = "测试失败，请检查录音、端点、密钥和模型后重试"
        field("API Key").assertIsFocused().assertIsDisplayed().assert(error(failure))
        assertMasked()
        field("API Key").performTextReplacement("other-fake")
        compose.onNodeWithText(failure).assertDoesNotExist()
        assertTrue(sheet.isShowing)
    }

    @Test
    fun persistenceExceptionCannotExposeCredentialsOrTargetDisabledId() {
        show()
        compose.runOnIdle { state.submit { record -> kotlin.error("Failure for ${record.apiKey}") } }
        field("模型名").assertIsFocused().assertIsDisplayed().assert(error("无法保存供应商配置，请检查存储空间或配置文件后重试"))
        assertMasked()
    }

    @Test
    @Config(qualifiers = "en-rUS-w393dp-h873dp-notnight-440dpi")
    fun localizedValidationAndPasswordActionsDoNotFallBackToChinese() {
        show(existing = null)
        compose.onNodeWithContentDescription("Show API key").assertExists()
        compose.onNodeWithText("Save").performClick()
        field("Provider ID").assertIsFocused().assert(error("Enter a provider ID"))
        field("Model names").assert(error("Enter at least one model name"))
    }

    private fun error(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.Error, text)
}
