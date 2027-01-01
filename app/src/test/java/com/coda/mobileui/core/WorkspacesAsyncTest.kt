package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspacesAsyncTest {
    @Test
    fun `select while a slow root is being checked does not wait or publish the stale result`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val original =
                object : File(ctx.cacheDir, "old-root") {
                    override fun isDirectory(): Boolean {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return true
                    }

                    override fun canWrite() = true
                }
            Workspaces::class.java.getDeclaredField("cachedRoot").apply {
                isAccessible = true
                set(Workspaces, original)
            }
            val next = File(ctx.cacheDir, "replacement")
            val first = async(start = CoroutineStart.UNDISPATCHED) { Workspaces.resolve(ctx) }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                Workspaces.select(ctx, next.absolutePath)
                assertFalse(first.isCompleted)
            } finally {
                release.countDown()
            }
            assertEquals(next, first.await())
            assertTrue(next.isDirectory)
        }

    @Test
    fun `a slow filesystem check holds neither the UI nor a second caller and selection invalidates it`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val checks = AtomicInteger()
            val slow =
                object : File(ctx.cacheDir, "slow") {
                    override fun isDirectory(): Boolean {
                        checks.incrementAndGet()
                        entered.countDown()
                        check(Looper.myLooper() != Looper.getMainLooper())
                        check(release.await(5, TimeUnit.SECONDS))
                        return true
                    }

                    override fun canWrite() = true
                }
            Workspaces::class.java.getDeclaredField("cachedRoot").apply {
                isAccessible = true
                set(Workspaces, slow)
            }
            val first = async(start = CoroutineStart.UNDISPATCHED) { Workspaces.resolve(ctx) }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val second = async(start = CoroutineStart.UNDISPATCHED) { Workspaces.resolve(ctx) }
                assertFalse(second.isCompleted)
                release.countDown()
                assertEquals(slow, first.await())
                assertEquals(slow, second.await())
                assertEquals(1, checks.get())
                val next = File(ctx.cacheDir, "chosen")
                Workspaces.select(ctx, next.absolutePath)
                assertEquals(next, Workspaces.resolve(ctx))
            } finally {
                release.countDown()
            }
        }
}
