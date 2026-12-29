package com.coda.mobileui.ui

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.LifecycleRegistry
import com.coda.mobileui.BaseActivity
import com.coda.mobileui.Motion
import com.coda.mobileui.OAuthSheet
import com.coda.mobileui.SettingsDetailActivity
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

/** 真正挂载浮层，手动推进退出过渡；销毁不应依赖下一帧或主线程消息。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ComposeSheetLifecycleTest {
    private fun launch() =
        Robolectric.buildActivity(ComponentActivity::class.java).setup().apply {
            // 和真实页面一样安装 ViewTree owners，并先建立窗口级 Recomposer。
            get().setContent {}
        }

    private fun finishAnimation() {
        shadowOf(Looper.getMainLooper()).idleFor(Motion.STANDARD + 1, TimeUnit.MILLISECONDS)
    }

    @Test
    fun destroyVisibleBypassesCloseRequestAndBlocksReentrantAndLateShows() {
        val controller = launch()
        val host = controller.get()
        val decor = host.window.decorView as ViewGroup
        val before = decor.childCount
        val calls = mutableListOf<String>()
        val sheet = ComposeCodaSheet(host)
        sheet
            .onDismiss {
                calls += "first"
                sheet.show()
                ComposeCodaSheet(host).show()
            }.onDismiss { calls += "last" }
            .show()
        sheet.navigate {
            title("child")
            onCloseRequest { calls += "intercept" }
        }
        assertEquals(before + 1, decor.childCount)

        controller.pause().stop().destroy()
        assertEquals(listOf("first", "last"), calls)
        assertFalse(sheet.isShowing)
        assertEquals(before, decor.childCount)
        sheet.show()
        sheet.dismiss()
        finishAnimation()
        assertEquals(before, decor.childCount)
        assertEquals(listOf("first", "last"), calls)
    }

    @Test
    fun destroyWhileClosingDrainsOnlyCurrentChainImmediately() {
        val controller = launch()
        val sheet = ComposeCodaSheet(controller.get())
        val calls = mutableListOf<String>()
        sheet.onDismiss { calls += "shown" }.show()
        sheet.dismiss(force = true)
        assertFalse(sheet.canReceiveResults)
        sheet.onDismiss { calls += "never shown" }
        assertTrue(calls.isEmpty())
        controller.pause().stop().destroy()
        assertEquals(listOf("shown"), calls)
        finishAnimation()
        assertEquals(listOf("shown"), calls)
    }

    @Test
    fun manualUpdateFoundDuringExitDoesNotReopenSheet() {
        // 只需要真实窗口和检查回调；不进 onCreate 渲染要求 JDK 21 的 backdrop。
        val host = Robolectric.buildActivity(SettingsDetailActivity::class.java).get()
        val decor = host.window.decorView as ViewGroup
        val before = decor.childCount
        val found = UpdateChecker.Result(ok = true, hasUpdate = true)
        var dismissed = false
        val sheet = ComposeCodaSheet(host).title("检查更新").onDismiss { dismissed = true }
        sheet.show()
        val visibleLog = ProgressLogState()
        host.showManualUpdateResult(sheet, visibleLog, found)
        assertFalse(visibleLog.running)
        assertEquals(before + 1, decor.childCount)

        sheet.dismiss()
        assertFalse(dismissed)
        val lateLog = ProgressLogState()
        host.showManualUpdateResult(sheet, lateLog, found)
        assertTrue(lateLog.running)
        assertEquals(before + 1, decor.childCount)
        finishAnimation()
        assertTrue(dismissed)
        assertEquals(before, decor.childCount)
    }

    @Test
    fun ordinaryCloseAfterNavigationRemainsAnimatedAndUnregistersObserver() {
        val controller = launch()
        val host = controller.get()
        // 首次挂载还会初始化窗口级的观察者；比较两次完整展示之间的基线。
        val lifecycle = host.lifecycle as LifecycleRegistry
        val warmup = ComposeCodaSheet(host)
        warmup.show()
        warmup.dismiss()
        finishAnimation()
        val before = lifecycle.observerCount
        var dismissed = 0
        var returned = 0
        val sheet = ComposeCodaSheet(host)
        sheet.title("parent").onDismiss { dismissed++ }.show()
        sheet.navigate {
            title("child")
            onCloseRequest {
                returned++
                navigate { title("parent") }
            }
        }
        sheet.dismiss()
        assertEquals(1, returned)
        assertTrue(sheet.isShowing)
        sheet.dismiss()
        sheet.dismiss()
        assertFalse(sheet.isShowing)
        assertEquals(0, dismissed)
        finishAnimation()
        assertEquals(1, dismissed)
        assertEquals(before, lifecycle.observerCount)
        controller.pause().stop().destroy()
        assertEquals(1, dismissed)
    }

    @Test
    fun reentrantShowThenDismissDuringReplacementDoesNotOrphanAnOverlay() {
        val controller = launch()
        val host = controller.get()
        val decor = host.window.decorView as ViewGroup
        val before = decor.childCount
        val calls = mutableListOf<String>()
        val sheet = ComposeCodaSheet(host)
        sheet
            .onDismiss {
                calls += "old"
                sheet.onDismiss { calls += "new" }.show()
                sheet.dismiss()
            }.show()
        sheet.dismiss()
        sheet.show()
        assertEquals(before + 1, decor.childCount)
        finishAnimation()
        assertEquals(listOf("old", "new"), calls)
        assertEquals(before, decor.childCount)
        controller.pause().stop().destroy()
    }

    @Test
    fun destroyAttachedOAuthRemovesPendingPollBeforeItRuns() {
        // 不启动 WebView 或渲染 backdrop，只需真实的 BaseActivity 生命周期和授权回调。
        val controller =
            Robolectric
                .buildActivity(BaseActivity::class.java)
                .create()
                .start()
                .resume()
        val host = controller.get()
        val sheet = ComposeCodaSheet(host)
        sheet.show()
        val oauth = OAuthSheet(host, OAuthProviders.all.first())
        oauth.attachTo(sheet)

        // 无会话、无网络：仅排入真实轮询的首个 tick，销毁前不推进时钟。
        fun field(name: String) =
            OAuthSheet::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .get(oauth)
        OAuthSheet::class.java
            .getDeclaredMethod("startPolling")
            .apply { isAccessible = true }
            .invoke(oauth)
        val handler = field("main") as Handler
        val tick = field("pollTick") as Runnable
        assertTrue(handler.hasCallbacks(tick))
        controller.pause().stop().destroy()
        assertEquals(true, field("closed"))
        assertEquals(false, field("polling"))
        assertNull(field("pollTick"))
        assertFalse(handler.hasCallbacks(tick))
    }
}
