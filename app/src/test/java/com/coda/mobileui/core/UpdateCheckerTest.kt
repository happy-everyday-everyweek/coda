package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class UpdateCheckerTest {
    private fun manifest(
        channel: String,
        code: Int,
    ): JSONObject =
        JSONObject()
            .put("channel", channel)
            .put("versionCode", code)
            .put("apkUrl", "https://github.com/o/r/releases/download/$channel/coda.apk")

    @Test
    fun `higher opposite channel cannot mask an installable update in either direction`() {
        for ((installed, other) in listOf("release" to "dev", "dev" to "release")) {
            val requests = mutableListOf<String>()
            val result =
                UpdateChecker.checkChannel(installed, currentVersionCode = 10) { url ->
                    val source =
                        when {
                            url.endsWith("/dev-latest/update-dev.json") -> "dev"
                            url.endsWith("/latest/download/update.json") -> "release"
                            else -> error("Unexpected manifest: $url")
                        }
                    requests += source
                    if (source == other) manifest(other, 12) else manifest(installed, 11)
                }
            assertEquals(listOf(installed), requests)
            assertTrue(result.ok && result.hasUpdate)
            assertEquals(installed, result.channel)
            assertEquals(11, result.versionCode)
        }
    }

    @Test
    fun `missing or misplaced manifest does not allow a channel switch`() {
        assertFalse(UpdateChecker.checkChannel("release", 10) { null }.ok)
        assertFalse(UpdateChecker.checkChannel("release", 10) { manifest("dev", 12) }.ok)
        val current = UpdateChecker.checkChannel("release", 10) { manifest("release", 10) }
        assertTrue(current.ok)
        assertFalse(current.hasUpdate)
    }

    @Test
    fun `both cancellation paths suppress an update`() {
        val cancel = Downloader.Cancel()
        val result =
            UpdateChecker.checkChannel("dev", 10, cancel = cancel) {
                cancel.cancel()
                manifest("dev", 11)
            }
        assertFalse(result.ok)
        assertEquals("检查已取消", result.error)
        assertEquals(result, UpdateChecker.checkChannel("dev", 10) { throw CancellationException() })
    }
}
