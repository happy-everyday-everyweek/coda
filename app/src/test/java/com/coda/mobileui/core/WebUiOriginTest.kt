package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web UI 的来源校验（#851）。
 *
 * `java.net.URI.getHost()` 对 IPv6 字面量返回带方括号的 `"[::1]"`，旧实现拿它跟裸写的
 * `"::1"` 比，于是 `http://[::1]:<port>/` 页面发来的 POST 全部 403；`localAddresses()`
 * 又只收 IPv4，IPv6 局域网来源同样被拒。这里锁住两件事：方括号剥离，以及按地址字节
 * 归一后比较（`::1` 与 `0:0:0:0:0:0:0:1` 是同一个主机）。
 */
class WebUiOriginTest {
    /** 模拟本机地址表，避免依赖运行测试那台机器的网卡。 */
    private val locals = listOf("192.168.1.171", "fd00:0:0:0:0:0:0:1", "fe80:0:0:0:0:0:0:1")

    private fun local(origin: String?): Boolean = WebUiOrigin.isLocalOrigin(origin) { locals }

    @Test
    fun `bracketed ipv6 loopback origin is local`() {
        // 就是 #851 报的那条：URI 给的是 "[::1]"，允许集合里写的是 "::1"。
        assertEquals("[::1]", java.net.URI("http://[::1]:8080").host)
        assertTrue(local("http://[::1]:8080"))
        assertTrue(local("http://[::1]"))
        assertTrue(local("http://[0:0:0:0:0:0:0:1]:8080"))
    }

    @Test
    fun `brackets are stripped before comparison`() {
        assertEquals("::1", WebUiOrigin.normalizeHost("[::1]"))
        assertEquals("::1", WebUiOrigin.normalizeHost("[::1]".uppercase()))
        assertEquals("localhost", WebUiOrigin.normalizeHost(" LocalHost "))
        // 只有一头有方括号时不剥离，避免削掉畸形值的首尾字符。
        assertEquals("[::1", WebUiOrigin.normalizeHost("[::1"))
        assertEquals("::1]", WebUiOrigin.normalizeHost("::1]"))
        assertNull(WebUiOrigin.normalizeHost(null))
        assertNull(WebUiOrigin.normalizeHost("   "))
        assertNull(WebUiOrigin.normalizeHost("[]"))
    }

    @Test
    fun `ipv6 lan origin is local`() {
        assertTrue(local("http://[fd00::1]:8080"))
        assertTrue(local("http://[FD00::1]:8080"))
        assertTrue(local("http://[fd00:0:0:0:0:0:0:1]:8080"))
        // 链路本地的 zone 只决定走哪张网卡，不参与地址比较。
        assertTrue(local("http://[fe80::1%25wlan0]:8080"))
    }

    @Test
    fun `ipv4 lan and loopback hosts are still local`() {
        assertTrue(local("http://192.168.1.171:8080"))
        assertTrue(local("http://127.0.0.1:8080"))
        assertTrue(local("http://localhost:8080"))
        assertTrue(local("http://LOCALHOST:8080"))
    }

    @Test
    fun `non canonical ipv4 spellings are not treated as ip literals`() {
        // 前导零在部分解析器里被当八进制，归一后可能指向另一个地址；只认规范十进制。
        assertEquals("127.000.000.001", WebUiOrigin.canonical("127.000.000.001"))
        assertFalse(local("http://127.000.000.001:8080"))
        assertFalse(local("http://2130706433:8080"))
    }

    @Test
    fun `malformed ipv6 origin is rejected without a dns lookup`() {
        // Origin 头完全由请求方控制：含冒号但不合法的值绝不能落到 InetAddress.getByName，
        // 那条路径会走 DNS，实测把处理线程卡了 20 秒。
        val started = System.nanoTime()
        assertFalse(local("http://zz::1:8080"))
        assertFalse(local("http://[zz::1]:8080"))
        assertFalse(local("http://[fd00::zz]:8080"))
        assertFalse(local("http://[::1::2]:8080"))
        assertFalse(local("http://[1:2:3:4:5:6:7:8:9]:8080"))
        assertFalse(local("http://[fd00::1"))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        // 纯语法判定是微秒级；给它留足余量，但远小于一次 DNS 超时。
        assertTrue("来源判定耗时 ${elapsedMs}ms，疑似发生了 DNS 解析", elapsedMs < 1_000)
    }

    @Test
    fun `foreign origins stay rejected`() {
        assertFalse(local("http://evil.example:8080"))
        assertFalse(local("http://192.168.1.172:8080"))
        assertFalse(local("http://[fd00::2]:8080"))
        assertFalse(local("http://10.0.0.5:8080"))
        // #773：null / 空 / 解析失败一律 fail-closed。
        assertFalse(local(null))
        assertFalse(local("null"))
        assertFalse(local(""))
        assertFalse(local("   "))
        assertFalse(local("http://[::1"))
        assertFalse(local("not a url"))
    }

    @Test
    fun `hostnames are never resolved through dns`() {
        // 域名只做小写比较：交给 InetAddress 会触发 DNS，把请求线程卡在解析上。
        assertEquals("evil.example", WebUiOrigin.canonical("Evil.Example"))
        assertFalse(WebUiOrigin.isLoopbackHost("evil.example"))
        assertTrue(WebUiOrigin.isLoopbackHost("::1"))
        assertTrue(WebUiOrigin.isLoopbackHost("127.0.0.1"))
        assertTrue(WebUiOrigin.isLoopbackHost("localhost"))
    }

    @Test
    fun `loopback does not need the interface list`() {
        // 回环是最常见的来源，不该为了它枚举一遍网卡。
        var touched = false
        val ok =
            WebUiOrigin.isLocalOrigin("http://[::1]:8080") {
                touched = true
                emptyList()
            }
        assertTrue(ok)
        assertFalse(touched)
    }

    @Test
    fun `access url brackets ipv6 hosts`() {
        assertEquals("[fd00::1]", WebUiOrigin.urlHost("fd00::1"))
        assertEquals("[fd00::1]", WebUiOrigin.urlHost("[fd00::1]"))
        assertEquals("[fe80::1%25wlan0]", WebUiOrigin.urlHost("fe80::1%wlan0"))
        assertEquals("[fe80::1%25wlan0]", WebUiOrigin.urlHost("[fe80::1%25wlan0]"))
        assertEquals("192.168.1.171", WebUiOrigin.urlHost("192.168.1.171"))
        assertEquals("localhost", WebUiOrigin.urlHost("localhost"))
        assertEquals("", WebUiOrigin.urlHost(null))
        // 拼出来的链接必须是能解析的 URL，且主机回读一致。
        val url = "http://" + WebUiOrigin.urlHost("fd00::1") + ":8080/"
        assertEquals("[fd00::1]", java.net.URI(url).host)
    }
}
