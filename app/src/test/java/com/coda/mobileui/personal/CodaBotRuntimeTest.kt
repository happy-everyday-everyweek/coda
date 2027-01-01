package com.coda.mobileui.personal

import android.app.Application
import androidx.activity.ComponentActivity
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CodaBotRuntimeTest {
    @Test
    fun retainedRuntimeUsesOnlyApplicationContext() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val runtime = CodaBotRuntime(activity, CodaBotProfile()) {}
        runtime.close()
        assertSame(activity.applicationContext, field("context").get(runtime))
    }

    @Test
    fun closeDetachesBothPageCallbacksWithoutWaitingForPython() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val runtime = CodaBotRuntime(activity, CodaBotProfile()) { activity.finish() }
        // 模拟已有 send 的错误处理器；不启动 Python，直接验证强引用边而不依赖 GC 时机。
        val error: (String) -> Unit = { activity.finish() }
        field("currentErrorCallback").set(runtime, error)
        runtime.close()
        runtime.send("late") { throw AssertionError("closed runtime invoked page") }
        assertNull(field("onMessage").get(runtime))
        assertNull(field("currentErrorCallback").get(runtime))
    }

    private fun field(name: String) = CodaBotRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }
}
