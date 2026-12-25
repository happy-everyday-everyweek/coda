package com.coda.mobileui.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * PetBarState 的皮肤加载（#1136 OCR high + #1025/#922 线程契约）：
 * - 构造期不读盘：初值是 [PetSkins.placeholder]（空调色板，不阻塞主线程），真实皮肤由
 *   [PetSkins.resolveCooperatively] / [SkinRequest] 在后台线程解析后换上；
 * - 自定义皮肤与缺失皮肤的回落都要能被装上（由 SkinRequest 令牌 + shouldApply 守卫保证）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi", application = Application::class)
class PetBarStateSkinTest {
    /** 每个用例前清空 PetSkins 的进程内缓存，保证「构造期」看到的是冷缓存状态。 */
    @Before
    fun resetPetSkinsCache() {
        for (name in listOf("cache", "published", "customEntry", "signatureState")) {
            val f = PetSkins::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(PetSkins, null)
        }
        val builtin = PetSkins::class.java.getDeclaredField("builtinLoaded")
        builtin.isAccessible = true
        builtin.setBoolean(PetSkins, false)
        val failedAt = PetSkins::class.java.getDeclaredField("builtinFailedAt")
        failedAt.isAccessible = true
        failedAt.setLong(PetSkins, 0L)
    }

    private fun awaitSkin(
        state: PetBarState,
        expectedId: String,
        timeoutMs: Long = 5_000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.skin.id == expectedId && !PetSkinsThreadPolicy.isBlank(state.skin)) return
            Thread.sleep(20)
        }
        assertEquals("皮肤应在后台解析完成后换上", expectedId, state.skin.id)
        assertTrue("皮肤应是解析出的真实皮肤而不是占位", !PetSkinsThreadPolicy.isBlank(state.skin))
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
    fun `constructor uses placeholder without resolving the skin on the main thread`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        SettingsStore.get(activity).petSkinId = "customclawd"
        installCustomSkin(activity, "customclawd", "自定义形象")
        val state = PetBarState(activity)
        // Robolectric PAUSED Looper：后台解析回来的 main.post 还没跑；
        // 构造期不应已经解出真实皮肤（那会阻塞主线程读盘/读 assets）。
        assertSame("构造期先用 PetSkins.placeholder，不阻塞主线程解析", PetSkins.placeholder, state.skin)
        assertTrue("占位皮肤没有调色板", state.skin.palette.isEmpty())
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
        // PetSkins.resolve 回落到默认皮肤（id 与请求 id 不同）；SkinRequest 令牌必须仍把它装上。
        awaitSkin(state, "clawd")
    }

    @Test
    fun `placeholder cannot replace an already rendered real skin`() {
        assertTrue(
            "占位皮肤只能用于首次布局（当前也是占位），不能覆盖真实皮肤",
            PetSkinsThreadPolicy.shouldApply(current = PetSkins.placeholder, next = PetSkins.placeholder),
        )
        // 真实皮肤与占位：shouldApply 由 #1025 的 PetSkinsThreadPolicyTest 钉住，
        // 这里只确认 PetBarState 的初值确实是那个空调色板的 placeholder。
        assertSame(PetSkins.placeholder, PetBarState(Robolectric.buildActivity(ComponentActivity::class.java).setup().get()).skin)
    }
}
