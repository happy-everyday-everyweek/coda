package com.coda.mobileui.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy
import com.coda.mobileui.personal.CodaBotProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** 每个用例前清空 PetSkins 的进程内缓存，保证「构造期」看到的是冷缓存状态。 */
    @Before
    fun resetPetSkinsCache() {
        for (name in listOf("cache", "published", "customEntry", "signatureState")) {
            val f = PetSkins::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(PetSkins, null)
        }
        val failedAt = PetSkins::class.java.getDeclaredField("builtinFailedAt")
        failedAt.isAccessible = true
        failedAt.setLong(PetSkins, 0L)
    }

    /** 模拟后台发布，让主线程轮询看到恢复，不依赖真实 IO 的完成时机。 */
    private fun publish(
        skins: List<PetSkin>,
        failedAt: Long = 0L,
    ) {
        val field = PetSkins::class.java.getDeclaredField("published")
        field.isAccessible = true
        field.set(PetSkins, PetSkins.Catalog(skins, failedAt))
    }

    @Test
    fun composeRecoversSameIdAndIgnoresPreviousSelection() {
        val main = shadowOf(Looper.getMainLooper())
        val id = mutableStateOf("clawd")
        val clawd = PetSkins.placeholder.copy(palette = mapOf("a" to "#ffffff"))
        val sprig = clawd.copy(id = "sprig")
        var rendered: PetSkin? = null
        publish(emptyList(), SystemClock.elapsedRealtime())
        compose.setContent {
            val skin = rememberPetSkin(id.value)
            SideEffect { rendered = skin }
        }
        compose.waitForIdle()
        assertSame(PetSkins.placeholder, rendered)
        publish(listOf(clawd, sprig))
        main.idleFor(600, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        assertSame(clawd, rendered)

        // 换到未就绪的 sprig：不清掉已显示的皮肤。再改回 clawd，迟到的 sprig 必须作废。
        publish(emptyList(), SystemClock.elapsedRealtime())
        id.value = "sprig"
        compose.waitForIdle()
        assertSame(clawd, rendered)
        publish(listOf(clawd, sprig))
        id.value = "clawd"
        compose.waitForIdle()
        main.idleFor(600, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        assertSame(clawd, rendered)
    }

    @Test
    fun disposedStageAndAvatarCancelTheirReloadWaiters() {
        val activity = compose.activity
        SettingsStore.get(activity).petEnabled = true
        val main = shadowOf(Looper.getMainLooper())
        val visible = mutableStateOf(true)
        var reads = 0
        val fallback = PetSkins.placeholder.copy(id = "custom", palette = mapOf("a" to "#ffffff"))
        val skins =
            object : AbstractList<PetSkin>() {
                override val size = 1

                override fun get(index: Int): PetSkin {
                    reads++
                    return fallback
                }
            }
        publish(skins, SystemClock.elapsedRealtime())
        compose.setContent {
            if (visible.value) {
                PetStage(pageKey = "pet")
                CodaBotAvatar(CodaBotProfile())
            }
        }
        compose.waitForIdle()
        assertTrue("站台与头像应在组合时请求皮肤", reads > 0)
        visible.value = false
        compose.waitForIdle()
        // 未作废的等待者在恢复时会尝试挑选皮肤；离开组合后不应再访问新列表。
        reads = 0
        publish(skins)
        main.idleFor(600, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        assertEquals("已销毁的组合仍在等待皮肤", 0, reads)
    }

    private fun idleUntil(ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            Thread.sleep(20)
        }
    }

    private fun awaitSkin(
        state: PetBarState,
        expectedId: String,
    ) {
        idleUntil { state.skin.id == expectedId && !PetSkinsThreadPolicy.isBlank(state.skin) }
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
    fun coldCustomFallbackRecoversBuiltinsWithoutMainThreadIo() {
        val activity = compose.activity
        installCustomSkin(activity, "customclawd", "自定义形象")
        val main = shadowOf(Looper.getMainLooper())
        val failAssets = AtomicBoolean(true)
        val touchedOnMain = AtomicBoolean(false)
        val context =
            object : ContextWrapper(activity) {
                override fun getApplicationContext(): Context = this

                override fun getAssets(): AssetManager {
                    if (Looper.myLooper() === Looper.getMainLooper()) touchedOnMain.set(true)
                    if (failAssets.get()) throw IOException("暂时无法读取内置皮肤")
                    return super.getAssets()
                }

                override fun getFilesDir(): File {
                    if (Looper.myLooper() === Looper.getMainLooper()) touchedOnMain.set(true)
                    return super.getFilesDir()
                }
            }
        val received = mutableListOf<String>()
        PetSkins.resolveCooperatively(context, "sprig", { false }) {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            received += it.id
        }
        idleUntil { received.isNotEmpty() }
        assertEquals(listOf("customclawd"), received)
        failAssets.set(false)
        main.idleFor(5, TimeUnit.SECONDS)
        idleUntil { received.size >= 2 }
        assertEquals(listOf("customclawd", "sprig"), received)
        assertTrue("内置与自定义皮肤都不能在主线程读取", !touchedOnMain.get())
    }

    @Test
    fun `constructor uses placeholder without resolving the skin on the main thread`() {
        val activity = compose.activity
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
        val activity = compose.activity
        SettingsStore.get(activity).petSkinId = "customclawd"
        installCustomSkin(activity, "customclawd", "自定义形象")
        val state = PetBarState(activity)
        awaitSkin(state, "customclawd")
        assertEquals("自定义皮肤标题", "自定义形象", state.skin.title)
    }

    @Test
    fun `missing skin falls back to the default skin`() {
        val activity = compose.activity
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
        SettingsStore.get(compose.activity).petSkinId = "clawd"
        val state = PetBarState(compose.activity)
        assertSame(PetSkins.placeholder, state.skin)
        // 务必等这一轮交付完成，不能让回调跨到下一用例清空缓存之后。
        awaitSkin(state, "clawd")
    }
}
