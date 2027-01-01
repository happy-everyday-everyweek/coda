package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CoreRuntimePayloadTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val assets = mutableMapOf("zcode" to "binary", "lib/test.so" to "library", "provider/config" to "v1")
    private val opens = mutableListOf<String>()

    private fun install(
        bad: String? = null,
        verifyAll: Boolean = false,
    ): Boolean {
        val manifest =
            assets.mapValues { (_, text) ->
                val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
                text.length.toLong() to hash
            }
        return CorePayload(temp.root, { name ->
            opens += name
            (if (name == bad) "x".repeat(assets.getValue(name).length) else assets.getValue(name)).byteInputStream()
        }, {}).install(manifest, verifyAll)
    }

    @Test
    fun `local builds fingerprint the APK once but never trust stale or partial manifests`() {
        val apk = temp.newFile("base.apk")
        val cache = File(temp.root, "local-manifest")

        fun derive() =
            localPayloadManifest(cache, apk, assets.keys) { name ->
                opens += name
                assets.getValue(name).byteInputStream()
            }
        val expected = derive()
        assertEquals(assets.keys.toList(), opens)
        opens.clear()
        assertEquals(expected, derive())
        assertTrue(opens.isEmpty())
        cache.writeText(cache.readText().dropLast(5))
        assertEquals(expected, derive())
        assertEquals(assets.keys.toList(), opens)
        opens.clear()
        apk.writeText("new apk")
        assets["provider/config"] = "v2"
        assertFalse(derive() == expected)
        assertEquals(assets.keys.toList(), opens)
    }

    @Test
    fun `independent installers overlap but both finish inside the backup gate on failure`() {
        val linux = CountDownLatch(1)
        val core = CountDownLatch(1)
        val completed = CountDownLatch(1)
        assertTrue(
            BackupTransaction.tryRun {
                val result =
                    prepareRuntimeFiles(
                        core = {
                            assertTrue(linux.await(3, TimeUnit.SECONDS))
                            core.countDown()
                            false
                        },
                        linux = {
                            linux.countDown()
                            assertTrue(core.await(3, TimeUnit.SECONDS))
                            assertFalse(BackupTransaction.tryRun {})
                            completed.countDown()
                            true
                        },
                    )
                assertEquals(false to true, result)
                assertEquals(0L, completed.count)
            },
        )
    }

    @Test
    fun `first install must match digest and a failed upgrade never publishes corrupt bytes`() {
        assertFalse(install("zcode"))
        assertFalse(File(temp.root, ".ready").exists())
        assertTrue(install())
        assets["provider/config"] = "v2"
        opens.clear()
        assertFalse(install("provider/config"))
        assertEquals("v1", File(temp.root, "provider/config").readText())
        assertEquals(listOf("provider/config", "provider/config"), opens)
        opens.clear()
        assertTrue(install())
        assertEquals(listOf("provider/config"), opens)
        assertEquals("v2", File(temp.root, "provider/config").readText())
    }

    @Test
    fun `after an unhealthy start even corruption with unchanged size and timestamp is repaired`() {
        assertTrue(install())
        val bin = File(temp.root, "zcode")
        val mtime = bin.lastModified()
        bin.writeText("broken")
        assertTrue(bin.setLastModified(mtime))
        opens.clear()
        assertTrue(install(verifyAll = true))
        assertEquals(listOf("zcode"), opens)
        assertEquals("binary", bin.readText())
    }

    @Test
    fun `reuse and repairs are per file including same size edits and deleted libraries`() {
        assertTrue(install())
        opens.clear()
        assertTrue(install())
        assertTrue(opens.isEmpty())
        val lib = File(temp.root, "lib/test.so")
        lib.writeText("changed")
        assertTrue(lib.setLastModified(1000))
        assertTrue(install())
        assertEquals(listOf("lib/test.so"), opens)
        assertTrue(lib.delete())
        opens.clear()
        assertTrue(install())
        assertEquals(listOf("lib/test.so"), opens)
        assets.remove("lib/test.so")
        assertTrue(install())
        assertFalse(lib.exists())
    }
}
