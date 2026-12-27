package com.coda.mobileui.core

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.coda.mobileui.core.UpdateInstaller.InstallResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpdateInstallerTest : LifecycleOwner {
    @get:Rule
    val temp = TemporaryFolder()
    private val apk by lazy {
        val file = temp.newFile("cached.apk")
        file.writeText("apk A")
        check(file.setReadOnly())
        UpdateInstaller.Apk(file, 2, UpdateChecker.channel, requireNotNull(AssetFetcher.sha256(file)))
    }

    override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }

    @Test
    fun `slow parser leaves UI free and launch runs only on UI`() {
        val ui = Thread.currentThread()
        val callbacks = LinkedBlockingQueue<Runnable>()
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        var parser: Thread? = null
        var launched: Thread? = null
        var handedOff: File? = null
        var result: InstallResult? = null
        UpdateInstaller.verifyAndLaunch(
            apk = apk,
            verifyArchive = {
                parser = Thread.currentThread()
                parsing.countDown()
                resume.await(5, TimeUnit.SECONDS)
            },
            postToMain = { callbacks.add(it) },
            lifecycle = lifecycle,
            isCurrent = { true },
            launch = {
                launched = Thread.currentThread()
                handedOff = it
                true
            },
            onResult = { result = it },
        )
        try {
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            assertNotSame(ui, parser)
            assertTrue(callbacks.isEmpty())
        } finally {
            resume.countDown()
        }
        val callback = requireNotNull(callbacks.poll(5, TimeUnit.SECONDS))
        assertNull(launched)
        // 模拟主线程回调排队期间缓存路径被替换，安装器不能读到替换后的文件。
        assertTrue(apk.file.delete())
        apk.file.writeText("apk B")
        callback.run()
        assertEquals("apk A", requireNotNull(handedOff).readText())
        assertSame(ui, launched)
        assertEquals(InstallResult.LAUNCHED, result)
    }

    @Test
    fun `dismissed or superseded request suppresses installer and UI callback`() {
        val callbacks = LinkedBlockingQueue<Runnable>()
        var active = true
        var launched = false
        var notified = false
        UpdateInstaller.verifyAndLaunch(
            apk = apk,
            verifyArchive = { true },
            postToMain = { callbacks.add(it) },
            lifecycle = lifecycle,
            isCurrent = { active },
            launch = {
                launched = true
                true
            },
            onResult = { notified = true },
        )
        val callback = requireNotNull(callbacks.poll(5, TimeUnit.SECONDS))
        active = false
        callback.run()
        assertFalse(launched)
        assertFalse(notified)
    }

    @Test
    fun `failed verification never launches installer`() {
        val callbacks = LinkedBlockingQueue<Runnable>()
        var result: InstallResult? = null
        UpdateInstaller.verifyAndLaunch(
            apk = apk,
            verifyArchive = { false },
            postToMain = { callbacks.add(it) },
            lifecycle = lifecycle,
            isCurrent = { true },
            launch = { error("invalid APK must not be launched") },
            onResult = { result = it },
        )
        requireNotNull(callbacks.poll(5, TimeUnit.SECONDS)).run()
        assertEquals(InstallResult.FAILED, result)
    }

    @Test
    fun `stopped sheet finishes verification and only explicit retry launches after resume`() {
        val callbacks = LinkedBlockingQueue<Runnable>()
        val results = mutableListOf<InstallResult>()
        var launches = 0

        fun request() {
            UpdateInstaller.verifyAndLaunch(
                apk = apk,
                verifyArchive = { true },
                postToMain = { callbacks.add(it) },
                lifecycle = lifecycle,
                isCurrent = { true },
                launch = {
                    launches++
                    true
                },
                onResult = { results.add(it) },
            )
        }
        request()
        val callback = requireNotNull(callbacks.poll(5, TimeUnit.SECONDS))
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        callback.run()
        assertEquals(listOf(InstallResult.PAUSED), results)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(0, launches)
        assertTrue(callbacks.isEmpty())

        request()
        requireNotNull(callbacks.poll(5, TimeUnit.SECONDS)).run()
        assertEquals(1, launches)
        assertEquals(listOf(InstallResult.PAUSED, InstallResult.LAUNCHED), results)
    }

    @Test
    fun `destroyed activity never updates the retained sheet or launches`() {
        val callbacks = LinkedBlockingQueue<Runnable>()
        UpdateInstaller.verifyAndLaunch(
            apk = apk,
            verifyArchive = { true },
            postToMain = { callbacks.add(it) },
            lifecycle = lifecycle,
            isCurrent = { true },
            launch = { error("destroyed activity must not launch") },
            onResult = { error("destroyed activity must not receive callbacks") },
        )
        val callback = requireNotNull(callbacks.poll(5, TimeUnit.SECONDS))
        lifecycle.currentState = Lifecycle.State.DESTROYED
        callback.run()
    }

    @Test
    fun `hashless download ignores same size files and partials even for the same URL`() {
        val dir = temp.root
        val source = File(dir, "source.apk")

        fun publish(manifest: Int) {
            ZipOutputStream(source.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(manifest)
            }
        }

        publish(1)
        val candidate =
            UpdateChecker.Result(
                ok = true,
                versionCode = 2,
                channel = UpdateChecker.channel,
                apkUrl = "https://github.com/o/r/download/latest.apk",
                apkSize = source.length(),
            )
        source.copyTo(File(dir, "coda-2.apk"))
        var downloads = 0

        fun fetch(sha: String?): UpdateInstaller.Apk =
            requireNotNull(
                UpdateInstaller.fetchApk(dir, candidate.copy(sha256 = sha)) { target, spec ->
                    assertNull(spec.sha256)
                    val part = File(dir, ResumeState.partNameFor(target.name))
                    assertFalse(part.exists())
                    if (!AssetFetcher.verify(target, spec)) {
                        downloads++
                        source.copyTo(target)
                    }
                    AssetFetcher.verify(target, spec)
                },
            )

        val a = fetch(null)
        source.copyTo(File(dir, ResumeState.partNameFor(a.file.name)))
        publish(2)
        assertEquals(a.file.length(), source.length())
        val b = fetch(" ")
        assertEquals(2, downloads)
        assertTrue(a.file != b.file)
        assertTrue(a.sha256 != b.sha256)
        assertEquals(AssetFetcher.sha256(source), b.sha256)
        assertEquals(AssetFetcher.sha256(a.file), a.sha256)
        assertTrue(UpdateInstaller.shouldKeepApk(b.file.name, candidate.versionCode))
    }

    @Test
    fun `cold start expires links from handoff time even for an old cached APK`() {
        assertTrue(apk.file.setLastModified(1_000L))
        val before = System.currentTimeMillis()
        val link = requireNotNull(UpdateInstaller.prepareForInstall(apk) { true })
        val after = System.currentTimeMillis()
        assertEquals(1_000L, link.lastModified())
        assertTrue(apk.file.delete())

        val day = TimeUnit.DAYS.toMillis(1)
        UpdateInstaller.cleanup(temp.root, keepVersionCode = 2, nowMs = before + day - 1)
        assertEquals("apk A", link.readText())
        UpdateInstaller.cleanup(temp.root, keepVersionCode = 2, nowMs = after + day)
        assertFalse(link.exists())
    }

    @Test
    fun `cleanup bounds republished copies and preserves active installer handoff`() {
        val active = requireNotNull(UpdateInstaller.prepareForInstall(apk) { true })
        val id = "a".repeat(32)
        val oldLink = temp.newFile("install-1000-$id.apk")
        val old = temp.newFile("coda-2.apk")
        assertTrue(old.setLastModified(1_000L))
        val current = temp.newFile("coda-2-$id.apk")
        val latest = temp.newFile("coda-3-${apk.sha256}.apk")
        val partial = temp.newFile("${latest.name}.part")

        UpdateInstaller.cleanup(temp.root, keepVersionCode = 2)

        assertFalse(old.exists())
        assertFalse(oldLink.exists())
        assertTrue(current.isFile && latest.isFile && partial.isFile)
        assertEquals("apk A", active.readText())
    }
}
