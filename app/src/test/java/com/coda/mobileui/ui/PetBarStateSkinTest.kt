package com.coda.mobileui.ui

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import com.coda.mobileui.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * PetBarState 的皮肤加载（#1136 OCR high）：
 * - 构造期不得同步解皮肤（resolveSkinSafely 会读 assets/自定义目录，阻塞 IO），
 *   初始先用不读盘的占位皮肤，真实皮肤在后台线程解析完再换上；
 * - 自定义皮肤与缺失皮肤的回落都要能被装上（按请求轮次号判定，不比较 resolved.id）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class PetBarStateSkinTest {
    private fun awaitSkin(
        state: PetBarState,
        expectedId: String,
        timeoutMs: Long = 5_000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.skin.id == expectedId) return
            Thread.sleep(20)
        }
        assertEquals("皮肤应在后台解析完成后换上", expectedId, state.skin.id)
    }

    /** 把内置 clawd 资产改名并补 title 后写进 filesDir/pet 自定义目录。 */
    private fun installCustomSkin(
        context: Context,
        id: String,
        title: String,
    ) {
        val json =
            context.assets
                .open("pet/clawd.json")
                .bufferedReader()
                .use { it.readText() }
        val renamed =
            json.replaceFirst(
                "\"name\": \"clawd\"",
                "\"name\": \"$id\",\n  \"title\": \"$title\"",
            )
        val dir = File(context.filesDir, "pet").apply { mkdirs() }
        File(dir, "$id.json").writeText(renamed)
    }

    @Test
    fun `constructor does not resolve the skin synchronously on the main thread`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        SettingsStore.get(activity).petSkinId = "customclawd"
        installCustomSkin(activity, "customclawd", "自定义形象")
        val state = PetBarState(activity)
        // Robolectric PAUSED Looper：后台解析回来的 main.post 还没跑；
        // 构造期不应已经同步解出皮肤（那会阻塞主线程读盘/读 assets）。
        assertEquals("构造期先用占位皮肤，不阻塞主线程解析", "pending", state.skin.id)
        awaitSkin(state, "customclawd")
    }

    @Test
    fun `custom skin is applied after background resolution`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        SettingsStore.get(activity).petSkinId = "customclawd"
        installCustomSkin(activity, "customclawd", "自定义形象")
        val state = PetBarState(activity)
        awaitSkin(state, "customclawd")
        assertEquals("自定义皮肤标题", "自定义形象", state.skin.title)
    }

    @Test
    fun `missing skin falls back to the default skin`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        SettingsStore.get(activity).petSkinId = "no-such-skin-id"
        val state = PetBarState(activity)
        // resolveSkinSafely 回落到默认皮肤（id 与请求 id 不同）；轮次号守卫必须仍把它装上。
        awaitSkin(state, "clawd")
    }
}
