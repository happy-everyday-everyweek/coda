package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class UpdateInstallerTest {
    @Test
    fun `slow parser leaves UI free and launch runs only on UI`() {
        val ui = Thread.currentThread()
        val callbacks = LinkedBlockingQueue<Runnable>()
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        var parser: Thread? = null
        var launched: Thread? = null
        var result: Boolean? = null
        UpdateInstaller.verifyAndLaunch(
            verify = {
                parser = Thread.currentThread()
                parsing.countDown()
                resume.await(5, TimeUnit.SECONDS)
            },
            postToMain = { callbacks.add(it) },
            isActive = { true },
            launch = {
                launched = Thread.currentThread()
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
        callback.run()
        assertSame(ui, launched)
        assertEquals(true, result)
    }

    @Test
    fun `activity gone after parsing suppresses installer and UI callback`() {
        val callbacks = LinkedBlockingQueue<Runnable>()
        var active = true
        var launched = false
        var notified = false
        UpdateInstaller.verifyAndLaunch(
            verify = { true },
            postToMain = { callbacks.add(it) },
            isActive = { active },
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
        var result: Boolean? = null
        UpdateInstaller.verifyAndLaunch(
            verify = { false },
            postToMain = { callbacks.add(it) },
            isActive = { true },
            launch = { error("invalid APK must not be launched") },
            onResult = { result = it },
        )
        requireNotNull(callbacks.poll(5, TimeUnit.SECONDS)).run()
        assertEquals(false, result)
    }
}
