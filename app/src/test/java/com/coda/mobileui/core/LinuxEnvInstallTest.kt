package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LinuxEnvInstallTest {
    @Test
    fun `failed probes retry without replacing user files but incomplete extraction is retried`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val linux = LinuxEnv(ctx)
        var extracts = 0
        var probes = 0
        val shell = File(linux.rootfs, "bin/sh")

        fun install(success: Boolean) =
            LinuxEnv(ctx).install({}, {
                extracts++
                linux.rootfs.deleteRecursively()
                shell.parentFile!!.mkdirs()
                shell.writeText("shell")
            }) {
                probes++
                success
            }
        assertFalse(install(false))
        assertFalse(linux.isReady())
        assertEquals(4, probes)
        val user = File(linux.rootfs, "user-file").apply { writeText("keep") }
        assertTrue(install(true))
        assertTrue(install(false))
        assertEquals(1, extracts)
        assertEquals(5, probes)
        assertEquals("keep", user.readText())
        // 同版 .installed 备份即使缺宿主侧 loader 也只补引导文件。
        val loader = File(linux.home, "bin/loader")
        assertTrue(loader.delete())
        assertTrue(install(false))
        assertTrue(loader.isFile)
        val original = loader.length()
        loader.writeText("damaged")
        assertTrue(install(false))
        assertEquals(original, loader.length())
        assertEquals("keep", user.readText())
        assertEquals(1, extracts)
        assertTrue(File(linux.home, LinuxEnv.MARKER).delete())
        assertTrue(shell.delete())
        assertTrue(install(true))
        assertEquals(2, extracts)
    }
}
