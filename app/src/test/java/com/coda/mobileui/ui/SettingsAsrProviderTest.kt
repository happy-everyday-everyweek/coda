package com.coda.mobileui.ui

import android.Manifest
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import com.coda.mobileui.SettingsData
import com.coda.mobileui.SettingsDetailActivity
import com.coda.mobileui.SnapshotKeys
import com.coda.mobileui.core.AsrClient
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.core.ProviderStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi", shadows = [SettingsAsrProviderTest.TestAsrClient::class])
class SettingsAsrProviderTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    // 只替代录音和上传。实际走 Activity 的保存、快照预热、同卡换页和关闭回调。
    @Implements(value = AsrClient::class, isInAndroidSdk = false)
    class TestAsrClient {
        @Implementation
        protected suspend fun transcribe(
            provider: ProviderStore.Provider,
            model: String,
            maxMs: Long,
            onRecording: ((AsrTester.Recorder) -> Unit)?,
            stopSignal: CompletableDeferred<Unit>,
        ): AsrTester.Result {
            stopSignal.await()
            yield() // 等停止按钮切到识别中，再交付结果。
            return AsrTester.Result.Ok("转写内容", model, 10)
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun withNewProviderForm(block: () -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        // 预先授权，不靠权限弹窗返回时的 onResume 刷新宿主。
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
        val intent =
            Intent(app, SettingsDetailActivity::class.java)
                .putExtra(SettingsDetailActivity.EXTRA_PAGE, SettingsDetailActivity.PAGE_PROVIDERS)
        ActivityScenario.launch<SettingsDetailActivity>(intent).use {
            awaitText("ASR 模型")
            compose.onNodeWithText("ASR 模型").performClick()
            awaitText("添加供应商")
            compose.onNodeWithText("Local ASR").assertDoesNotExist()
            compose.onNodeWithText("添加供应商").performClick()
            field("供应商 ID").performTextReplacement("local-asr")
            field("显示名称").performTextReplacement("Local ASR")
            block()
        }
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label, substring = true))

    private fun saveAndTest() {
        field("转写模型名").performTextReplacement("asr")
        compose.onNodeWithText("保存并测试").performScrollTo().performClick()
        compose.onNodeWithText("停止并识别").assertIsDisplayed()
    }

    @Test
    fun closingSuccessfulTestShowsSavedProviderWithoutResumingActivity() {
        withNewProviderForm {
            saveAndTest()
            compose.onNodeWithText("停止并识别").performClick()
            compose.onNodeWithText("识别成功").assertIsDisplayed()
            compose.onNodeWithText("知道了").performClick()
            compose.onNodeWithText("识别成功").assertDoesNotExist()
            awaitText("Local ASR")
            compose.onNodeWithText("Local ASR").assertIsDisplayed()
        }
    }

    @Test
    fun cancellingRecordingStillShowsSavedProvider() {
        withNewProviderForm {
            saveAndTest()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("停止并识别").assertDoesNotExist()
            awaitText("Local ASR")
            compose.onNodeWithText("Local ASR").assertIsDisplayed()
        }
    }

    @Test
    fun cancellingInvalidFormDoesNotAddProvider() {
        withNewProviderForm {
            compose.onNodeWithText("保存并测试").performScrollTo().performClick()
            compose.onNodeWithText("请至少输入一个模型名").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("添加供应商").assertIsDisplayed()
            compose.onNodeWithText("Local ASR").assertDoesNotExist()
        }
    }
}
