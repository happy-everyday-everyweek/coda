package com.coda.mobileui.core

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserControlStartupTest {
    private fun list(): JSONArray =
        BrowserControl::class.java.getDeclaredMethod("listBackends").run {
            isAccessible = true
            invoke(BrowserControl) as JSONArray
        }

    private fun execute(
        method: String,
        generation: Int,
    ): JSONObject {
        val params = JSONObject().put("command", JSONObject().put("method", method)).put("browserGeneration", generation)
        val task =
            FutureTask {
                BrowserControl::class.java.getDeclaredMethod("execute", JSONObject::class.java, Long::class.javaPrimitiveType).run {
                    isAccessible = true
                    invoke(BrowserControl, params, System.currentTimeMillis()) as JSONObject
                }
            }
        Thread(task).start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!task.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        return task.get(1, TimeUnit.SECONDS)
    }

    @Test
    fun `replacement host stays cold and stale detach cannot destroy its engine`() {
        val old = Robolectric.buildActivity(Activity::class.java).setup()
        val next = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            BrowserControl.attachActivity(old.get())
            val original = list().getJSONObject(0).getInt("generation")
            assertTrue(execute("back", original).getBoolean("ok"))
            BrowserControl.attachActivity(next.get())
            assertFalse(BrowserControl.hasEngineInstance())
            assertFalse(execute("back", original).getBoolean("ok"))
            val replacement = list().getJSONObject(0).getInt("generation")
            assertTrue(replacement > original)
            assertTrue(execute("back", replacement).getBoolean("ok"))
            BrowserControl.detachActivity(old.get())
            assertTrue(BrowserControl.hasEngineInstance())
        } finally {
            BrowserControl.detachActivity()
            old.close()
            next.close()
        }
    }

    @Test
    fun `listing and enabling stay cold and first non navigation command creates a single view for this generation`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val host = activity.get()
        val root = requireNotNull(host.findViewById<ViewGroup>(android.R.id.content))
        val before = root.childCount
        try {
            BrowserControl.attachActivity(host)
            BrowserControl.setEnabled(host, true)
            val gen = list().getJSONObject(0).getInt("generation")
            assertTrue(execute("capabilities", gen).getBoolean("ok"))
            assertFalse(BrowserControl.hasEngineInstance())
            assertEquals(before, root.childCount)
            repeat(2) { assertTrue(execute("back", gen).getBoolean("ok")) }
            assertEquals(before + 1, root.childCount)
            assertTrue(root.getChildAt(before) is WebView)
            assertEquals(gen, list().getJSONObject(0).getInt("generation"))
            BrowserControl.setEnabled(host, false)
            assertEquals(0, list().length())
            assertEquals(before, root.childCount)
            BrowserControl.setEnabled(host, true)
            assertFalse(execute("back", gen).getBoolean("ok"))
            assertFalse(BrowserControl.hasEngineInstance())
            assertTrue(list().getJSONObject(0).getInt("generation") > gen)
        } finally {
            BrowserControl.detachActivity()
            activity.close()
        }
        assertEquals(0, list().length())
    }
}
