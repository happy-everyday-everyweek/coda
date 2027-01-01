package com.coda.mobileui.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Field
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 静默更新的「重试欠账」状态转移（#986）。
 *
 * [SilentUpdater.takeReady] 发现已下好的包被系统清掉时要复位 `started` 闸门，
 * 让本进程还能重新下载；但如果此刻刚好有流程在跑，直接复位等于下载中途开门，
 * 两个线程会抢同一个 `.part` 文件。修复（PR #881 / `46edd1e3`）的做法是记一笔
 * `retryPending`：在跑的流程结束时若没发布新包，由它的 finally 补做复位；
 * 发布了新包则把欠账清掉、闸门保持锁住（维持「一次会话只跑一次」）。
 *
 * `checkAndFetch()` 在 JVM 单测里会被主线程检查直接拒绝（android.jar 是桩，
 * `myLooper() == getMainLooper()`），所以这里分两层验证：
 *
 * 1. 反射摆出状态后直接调 `takeReady()`，锁住「有流程在跑就欠账、没有就立即复位」；
 * 2. 读源码锁住 `checkAndFetch()` 的 finally 补课与发布后的欠账清零——这一层回退时
 *    现有 `SilentUpdaterReadyTest` 依然全绿（它只测 `Ready.usable()`），只有本守卫能拦住。
 */
class SilentUpdaterRetryGateTest {
    private fun field(name: String): Field = SilentUpdater::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun flag(name: String): Boolean = (field(name).get(SilentUpdater) as AtomicBoolean).get()

    private fun readyRef(): AtomicReference<SilentUpdater.Ready?> {
        @Suppress("UNCHECKED_CAST")
        return field("readyRef").get(SilentUpdater) as AtomicReference<SilentUpdater.Ready?>
    }

    private fun setGate(
        started: Boolean,
        inFlight: Boolean,
        retryPending: Boolean,
        ready: SilentUpdater.Ready?,
    ) {
        (field("started").get(SilentUpdater) as AtomicBoolean).set(started)
        (field("inFlight").get(SilentUpdater) as AtomicBoolean).set(inFlight)
        (field("retryPending").get(SilentUpdater) as AtomicBoolean).set(retryPending)
        readyRef().set(ready)
    }

    /** 每个用例后还原单例状态，避免顺序依赖。 */
    @After
    fun resetGate() {
        setGate(started = false, inFlight = false, retryPending = false, ready = null)
    }

    private fun result(): UpdateChecker.Result = UpdateChecker.Result(ok = true, hasUpdate = true, versionCode = 2, versionName = "0.0.2")

    private fun tempDir(): File = Files.createTempDirectory("silent-gate").toFile().apply { deleteOnExit() }

    /** 已记录但文件已被系统清掉的快照。 */
    private fun staleReady(): SilentUpdater.Ready = SilentUpdater.Ready(result(), File(tempDir(), "coda-2.apk"))

    @Test
    fun `流程在跑时 takeReady 只欠账不复位闸门`() {
        setGate(started = true, inFlight = true, retryPending = false, ready = staleReady())

        val taken = SilentUpdater.takeReady()

        assertNull("失效快照不能交付", taken)
        assertNull("失效快照要被清掉，下一次才能重新发布", readyRef().get())
        assertTrue("有流程在跑时闸门必须保持锁住（#819）", flag("started"))
        assertTrue("必须记下重试欠账，交给在跑的流程结束后补课（#986）", flag("retryPending"))
    }

    @Test
    fun `没有流程在跑时 takeReady 直接复位闸门且不留欠账`() {
        setGate(started = true, inFlight = false, retryPending = false, ready = staleReady())

        val taken = SilentUpdater.takeReady()

        assertNull(taken)
        assertNull(readyRef().get())
        assertFalse("无流程在跑时清掉失效快照后应直接放行重试（#819）", flag("started"))
        assertFalse("直接复位成功就不该留下欠账", flag("retryPending"))
    }

    @Test
    fun `可用快照照常交付且不动闸门`() {
        val file = File(tempDir(), "coda-2.apk").apply { writeText("apk") }
        val ready = SilentUpdater.Ready(result(), file)
        setGate(started = true, inFlight = false, retryPending = false, ready = ready)

        val taken = SilentUpdater.takeReady()

        assertEquals("交付的应是记录里的同一份快照", ready.result to ready.file, taken)
        assertTrue("交付已就绪的包不需要动闸门", flag("started"))
        assertFalse("正常交付不产生重试欠账", flag("retryPending"))
        assertEquals("takeReady 只交付不清快照，安装流程负责后续", ready, readyRef().get())
    }

    @Test
    fun `应用未重启时新清单不能复用旧版本或同版本不同渠道和摘要的包`() {
        val file = File(tempDir(), "coda-2.apk").apply { writeText("apk") }
        val cached = result().copy(channel = "release", sha256 = "ab".repeat(32))
        val ready = SilentUpdater.Ready(cached, file)
        setGate(started = true, inFlight = false, retryPending = false, ready = ready)

        assertEquals(file, SilentUpdater.readyFor(cached)?.file)
        assertNull(SilentUpdater.readyFor(cached.copy(versionCode = 3)))
        assertNull(SilentUpdater.readyFor(cached.copy(channel = "dev")))
        assertNull(SilentUpdater.readyFor(cached.copy(sha256 = "cd".repeat(32))))
        assertNull(SilentUpdater.readyFor(cached.copy(sha256 = null)))
        assertEquals(ready, readyRef().get())
        assertEquals(file, SilentUpdater.readyFor(cached.copy(sha256 = "AB".repeat(32)))?.file)
    }

    @Test
    fun `同版本重发不覆盖旧卡片且同路径换包过不了交付前校验`() {
        val dir = tempDir()
        val source = File(dir, "source.apk")

        fun publish(content: String): Pair<UpdateChecker.Result, UpdateInstaller.Apk> {
            source.writeText(content)
            val candidate = result().copy(channel = UpdateChecker.channel, sha256 = AssetFetcher.sha256(source))
            val apk =
                UpdateInstaller.fetchApk(dir, candidate) { target, spec ->
                    source.copyTo(target, overwrite = true)
                    AssetFetcher.verify(target, spec)
                }
            return candidate to requireNotNull(apk)
        }

        val (first, a) = publish("apk A")
        readyRef().set(SilentUpdater.Ready(first, a.file))
        val snapshot = requireNotNull(SilentUpdater.readyFor(first))
        val (second, b) = publish("apk B")
        assertNull(SilentUpdater.readyFor(second))
        assertEquals(a, snapshot)
        assertTrue(a.file != b.file)
        assertTrue(a.file.name.contains(a.sha256))
        assertTrue(UpdateInstaller.shouldKeepApk(a.file.name, first.versionCode))
        assertEquals("apk A", a.file.readText())

        // 元数据与文件名都没变，甚至长度相同；不能只靠签名者决定是否交付。
        assertTrue(a.file.delete())
        b.file.copyTo(a.file)
        assertNull(UpdateInstaller.prepareForInstall(snapshot) { true })
        assertNull(SilentUpdater.readyFor(first))
        dir.deleteRecursively()
    }

    @Test
    fun `无摘要清单在下载前提示并返回（源码守卫）`() {
        val body = checkAndFetchBody()
        assumeTrue("找不到 SilentUpdater.kt，跳过源码守卫", body != null)
        val norm = requireNotNull(body).replace(Regex("\\s+"), " ")
        val guard = norm.indexOf("if (r.sha256.isNullOrBlank())")
        val download = norm.indexOf("UpdateInstaller.download(")
        assertTrue("无摘要判断应先于预下载", guard >= 0 && guard < download)
        assertTrue(norm.substring(guard, download).contains("deliver(onReady, r, file = null) return"))
    }

    @Test
    fun `流程结束无就绪包时按欠账复位闸门（源码守卫）`() {
        val body = checkAndFetchBody()
        assumeTrue("找不到 SilentUpdater.kt，跳过源码守卫", body != null)
        requireNotNull(body)
        val norm = body.replace(Regex("\\s+"), " ")

        // 补课：finally 里释放 inFlight 之后，没有新包且确实欠着一次重试，才复位 started。
        val compensation =
            "if (readyRef.get() == null && retryPending.compareAndSet(true, false)) { started.set(false)"
        assertTrue(
            "checkAndFetch() 的 finally 必须在无就绪包时按 retryPending 复位闸门（#986）",
            norm.contains(compensation),
        )
        val release = norm.indexOf("inFlight.set(false)")
        assertTrue("finally 里应有 inFlight.set(false) 释放流程标记", release >= 0)
        assertTrue("补课必须在释放 inFlight 之后，否则会把在跑的流程误判成已结束", norm.indexOf(compensation) > release)

        // 发布新包后要清掉欠账：本次流程已经兑现重试，闸门保持锁住。
        val publish = norm.indexOf("readyRef.set(Ready(r, file))")
        val settle = norm.indexOf("retryPending.set(false)")
        assertTrue("checkAndFetch() 应在下载完成后发布 readyRef.set(Ready(r, file))", publish >= 0)
        assertTrue("发布新包后必须清掉 retryPending，欠账已兑现", settle > publish)
    }

    private fun checkAndFetchBody(): String? {
        val text = source("app/src/main/java/com/coda/mobileui/core/SilentUpdater.kt") ?: return null
        return functionBody(code(text), "fun checkAndFetch(")
    }

    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /**
     * 去掉注释，避免文档性的说明文字参与匹配。
     *
     * 按字符扫描而不是正则：源码里有 `"https://…"` 这类字符串字面量，一律按 `//`
     * 截断会把它们截成半个字符串，连花括号配平都会算错。
     */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val escaped = inString && c == '\\'
            val quote = c == '"'
            val lineComment = !inString && c == '/' && next == '/'
            val blockComment = !inString && c == '/' && next == '*'
            when {
                escaped -> {
                    out.append(c)
                    if (i + 1 < text.length) out.append(text[i + 1])
                    i += 2
                    continue
                }

                quote -> {
                    inString = !inString
                    out.append(c)
                }

                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                    continue
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /** 取出某个函数的整个函数体（按花括号配平，字符串与注释已在 [code] 里处理）。 */
    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        require(start >= 0) { "SilentUpdater 里找不到 $signature" }
        val open = source.indexOf('{', start)
        require(open > start) { "$signature 没有函数体" }
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
            i++
        }
        error("$signature 的花括号不配平")
    }
}
