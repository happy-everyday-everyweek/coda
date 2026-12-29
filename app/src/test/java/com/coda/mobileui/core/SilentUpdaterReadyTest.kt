package com.coda.mobileui.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 静默更新的就绪状态。
 *
 * 结果与文件必须成对有效：包被系统清理后不能还当成「已就绪」，
 * 而且各处的有效性判断要一致（之前一处只判 isFile、另一处还判非空）。
 *
 * 另外锁定投递侧的复验：deliver 切主线程是异步 post，入队时文件还在、
 * 轮到执行时可能已被系统清理，此时不能把已消失的 File 交给回调。
 */
class SilentUpdaterReadyTest {
    private fun file(content: String): File {
        val dir = Files.createTempDirectory("silent").toFile()
        dir.deleteOnExit()
        return File(dir, "coda-1.apk").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    private fun result(): UpdateChecker.Result = UpdateChecker.Result(ok = true, hasUpdate = true, versionCode = 2, versionName = "0.0.2")

    @Test
    fun `existing non empty package is usable`() {
        assertTrue(SilentUpdater.Ready(result(), file("apk")).usable())
    }

    @Test
    fun `zero length package is not usable`() {
        assertFalse(SilentUpdater.Ready(result(), file("")).usable())
    }

    @Test
    fun `deleted package is not usable`() {
        val f = file("apk")
        val ready = SilentUpdater.Ready(result(), f)
        assertTrue(ready.usable())
        f.delete()
        assertFalse(ready.usable())
    }

    @Test
    fun `missing package is not usable`() {
        val dir = Files.createTempDirectory("silent").toFile()
        dir.deleteOnExit()
        assertFalse(SilentUpdater.Ready(result(), File(dir, "gone.apk")).usable())
    }

    @Test
    fun `delivery hands over a package that is still present`() {
        val f = file("apk")
        var delivered: File? = null
        SilentUpdater.deliverNow({ _, apk -> delivered = apk }, result(), f)
        assertSame(f, delivered)
    }

    @Test
    fun `hashless update reaches the prompt without a prefetched package`() {
        for (digest in listOf(null, " ")) {
            val candidate = result().copy(sha256 = digest)
            var delivered: UpdateChecker.Result? = null
            SilentUpdater.deliverNow(
                callback = { update, file ->
                    assertNull(file)
                    delivered = update
                },
                result = candidate,
                file = null,
            )
            assertSame(candidate, delivered)
            assertNull(SilentUpdater.readyFor(candidate))
        }
    }

    @Test
    fun `delivery is skipped when the package vanished before the callback ran`() {
        val f = file("apk")
        // 模拟主线程 post 排队期间系统清理缓存：入队时文件还在，执行时已消失。
        f.delete()
        var delivered: File? = null
        SilentUpdater.deliverNow({ _, apk -> delivered = apk }, result(), f)
        assertNull(delivered)
    }

    @Test
    fun `delivery is skipped for an empty package`() {
        val f = file("")
        var delivered: File? = null
        SilentUpdater.deliverNow({ _, apk -> delivered = apk }, result(), f)
        assertNull(delivered)
    }
}
