package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/**
 * 清单重定向的逐跳复核（#845）。
 *
 * 以前 `Downloader.open` 打开了 `instanceFollowRedirects`，而信任校验只发生在首个
 * URL 上：允许主机 302 到任意地址后仍被当成可信来源，https→http 的跨协议跳转也会跟。
 * 这里用假连接穷举「允许主机 → 非允许主机」「https→http」「超限」等真机上难以复现的
 * 场景，把 [Downloader.followRedirects] 的判定钉死。
 */
class ManifestRedirectTest {
    /** 只回答状态码与 Location 的假连接。 */
    private class FakeConn(
        private val code: Int,
        private val location: String?,
    ) : HttpURLConnection(URL("https://example.invalid/x")) {
        var disconnected = false

        override fun getResponseCode(): Int = code

        override fun getHeaderField(name: String?): String? = if (name.equals("Location", ignoreCase = true)) location else null

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun connect() {}
    }

    private fun req(url: String) = Downloader.Request(url = url)

    private fun run(
        start: String,
        responses: Map<String, FakeConn>,
    ): Pair<HttpURLConnection?, List<String>> {
        val opened = mutableListOf<String>()
        val out =
            Downloader.followRedirects(req(start), UpdateTrust::trustedRedirectTarget, null) { r ->
                opened += r.url
                responses[r.url] ?: throw IllegalStateException("未预期的连接：${r.url}")
            }
        return out to opened
    }

    @Test
    fun `允许主机跳转到非允许主机被拒绝`() {
        val start = "https://github.com/o/r/releases/download/v1/m.json"
        val (out, opened) =
            run(
                start,
                mapOf(start to FakeConn(302, "https://evil.test/m.json")),
            )
        // 落点不是可信主机：整条跟随失败，且绝不去打开 evil.test。
        assertNull(out)
        assertEquals(listOf(start), opened)
    }

    @Test
    fun `允许主机到 GitHub 资产 CDN 的官方跳转被接受`() {
        val start = "https://github.com/o/r/releases/download/dev-latest/update-dev.json"
        val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/x?jwt=1"
        val (out, opened) =
            run(
                start,
                mapOf(
                    start to FakeConn(302, asset),
                    asset to FakeConn(200, null),
                ),
            )
        assertNotNull(out)
        assertEquals(listOf(start, asset), opened)
    }

    @Test
    fun `https 到 http 的跨协议跳转被拒绝`() {
        val start = "https://github.com/o/r/releases/download/v1/m.json"
        val (out, opened) =
            run(
                start,
                mapOf(start to FakeConn(302, "http://raw.githubusercontent.com/o/r/m.json")),
            )
        assertNull(out)
        assertEquals(listOf(start), opened)
    }

    @Test
    fun `首跳直接指向资产 CDN 也按官方出处校验拒绝`() {
        // 清单原始出处必须是官方域，不能一上来就指到对象存储。
        val start = "https://release-assets.githubusercontent.com/github-production-release-asset/x"
        val (out, opened) = run(start, mapOf(start to FakeConn(200, null)))
        assertNull(out)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `跳数不超过上限时成功`() {
        val a = "https://github.com/o/r/a"
        val b = "https://github.com/o/r/b"
        val c = "https://github.com/o/r/c"
        val d = "https://github.com/o/r/d"
        val (out, opened) =
            run(
                a,
                mapOf(
                    a to FakeConn(302, b),
                    b to FakeConn(302, c),
                    c to FakeConn(302, d),
                    d to FakeConn(200, null),
                ),
            )
        assertNotNull(out)
        assertEquals(listOf(a, b, c, d), opened)
    }

    @Test
    fun `超过跳数上限即失败`() {
        val urls = (0..4).map { "https://github.com/o/r/$it" }
        val responses =
            urls.dropLast(1).mapIndexed { i, u -> u to FakeConn(302, urls[i + 1]) }.toMap() +
                (urls.last() to FakeConn(200, null))
        val (out, opened) = run(urls.first(), responses)
        assertNull(out)
        // MAX_MANIFEST_REDIRECTS=3：最多跟进 3 次，第 4 次重定向直接失败。
        assertEquals(UpdateTrust.MAX_MANIFEST_REDIRECTS + 1, opened.size)
    }

    @Test
    fun `重定向缺少 Location 判失败`() {
        val start = "https://github.com/o/r/m.json"
        val (out, _) = run(start, mapOf(start to FakeConn(302, null)))
        assertNull(out)
    }

    @Test
    fun `相对 Location 会解析成绝对地址`() {
        val start = "https://github.com/o/r/releases/download/v1/m.json"
        val resolved = "https://github.com/o/r/releases/download/v1/update.json"
        val (out, opened) =
            run(
                start,
                mapOf(
                    start to FakeConn(302, "update.json"),
                    resolved to FakeConn(200, null),
                ),
            )
        assertNotNull(out)
        assertEquals(listOf(start, resolved), opened)
    }

    @Test
    fun `发生重定向的连接会被断开`() {
        val start = "https://github.com/o/r/m.json"
        val redirect = FakeConn(302, "https://github.com/o/r/n.json")
        val end = "https://github.com/o/r/n.json"
        val (out, _) =
            run(
                start,
                mapOf(
                    start to redirect,
                    end to FakeConn(200, null),
                ),
            )
        assertNotNull(out)
        assertTrue("重定向的连接必须断开回收", redirect.disconnected)
    }
}
