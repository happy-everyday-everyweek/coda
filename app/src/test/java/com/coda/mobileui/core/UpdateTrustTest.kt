package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新的信任边界。
 *
 * 清单与 sha256 同源就不可信：镜像能同时改写下载地址、摘要与版本号，
 * 客户端「校验自洽」照样通过。所以清单只能来自官方域名，签名指纹必须比对。
 */
class UpdateTrustTest {
    private val pin = "A".repeat(64)

    @Test
    fun `official https hosts are trusted for the manifest`() {
        assertTrue(UpdateTrust.trustedManifestUrl("https://github.com/o/r/releases/download/v1/m.json"))
        assertTrue(UpdateTrust.trustedManifestUrl("https://api.github.com/repos/o/r/releases/latest"))
        assertTrue(UpdateTrust.trustedManifestUrl("https://raw.githubusercontent.com/o/r/main/m.json"))
    }

    @Test
    fun `third party mirrors are not trusted for the manifest`() {
        assertFalse(UpdateTrust.trustedManifestUrl("https://ghproxy.net/https://github.com/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://mirror.example.com/m.json"))
    }

    @Test
    fun `plain http and malformed urls are rejected`() {
        assertFalse(UpdateTrust.trustedManifestUrl("http://github.com/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("not a url"))
    }

    @Test
    fun `lookalike host is rejected`() {
        assertFalse(UpdateTrust.trustedManifestUrl("https://github.com.evil.test/m.json"))
    }

    @Test
    fun `non default port is rejected`() {
        // 官方域名 + 非默认端口是另一台监听者：8443 上的「github.com」照样是攻击者。
        assertFalse(UpdateTrust.trustedManifestUrl("https://github.com:8443/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://api.github.com:8080/repos/o/r/releases/latest"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://raw.githubusercontent.com:4443/o/r/main/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://github.com:0/o/r/m.json"))
        // 显式写默认端口与不写等价，仍放行——否则 CI 清单换个写法就会失效。
        assertTrue(UpdateTrust.trustedManifestUrl("https://github.com:443/o/r/m.json"))
    }

    @Test
    fun `urls carrying userinfo are rejected`() {
        // userInfo 会进日志与错误信息，也让「看到的主机」与真实连接的主机不一致。
        assertFalse(UpdateTrust.trustedManifestUrl("https://user@github.com/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://user:pass@github.com/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://@github.com/o/r/m.json"))
        assertFalse(UpdateTrust.trustedManifestUrl("https://user@github.com:443/o/r/m.json"))
        // 把允许域名塞进 userInfo、真正的主机是攻击者：host 校验本来就会拒，
        // 这里一并钉住，避免以后用「首个 @ 之前」之类的手工切分把它放进来。
        assertFalse(UpdateTrust.trustedManifestUrl("https://github.com@evil.test/m.json"))
    }

    @Test
    fun `fingerprint normalization accepts colon separated form`() {
        val colon = (1..32).joinToString(":") { "AA" }
        assertEquals(pin, UpdateTrust.normalizeFingerprint(colon))
        assertEquals(pin, UpdateTrust.normalizeFingerprint(pin.lowercase()))
    }

    @Test
    fun `invalid fingerprint is rejected`() {
        assertNull(UpdateTrust.normalizeFingerprint("AA:BB"))
        assertNull(UpdateTrust.normalizeFingerprint("Z".repeat(64)))
        assertNull(UpdateTrust.normalizeFingerprint(null))
    }

    @Test
    fun `signer must match the pin`() {
        assertTrue(UpdateTrust.signerMatches(pin, pin.lowercase()))
        assertFalse(UpdateTrust.signerMatches(pin, "B".repeat(64)))
    }

    @Test
    fun `missing pin never allows installation`() {
        assertFalse(UpdateTrust.signerMatches(null, pin))
        assertFalse(UpdateTrust.signerMatches("", pin))
        assertFalse(UpdateTrust.signerMatches(pin, null))
    }

    // ---- #845：重定向落点的逐跳信任判定 ----

    @Test
    fun `github release assets are accepted only as redirect targets, never as first hop`() {
        val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/x?jwt=1"
        // 作为首跳（清单原始出处）不可信：真正出处必须是官方 github.com 一类域名。
        assertFalse(UpdateTrust.trustedRedirectTarget(asset, firstHop = true))
        // 作为 GitHub 302 之后的落点可信——这正是官方资产字节所在。
        assertTrue(UpdateTrust.trustedRedirectTarget(asset, firstHop = false))
        assertTrue(
            UpdateTrust.trustedRedirectTarget(
                "https://objects.githubusercontent.com/github-production-release-asset/y",
                firstHop = false,
            ),
        )
    }

    @Test
    fun `arbitrary host redirect target is rejected`() {
        // 允许主机 302 到任意地址后必须被拦下，不能继续当成可信来源。
        assertFalse(UpdateTrust.trustedRedirectTarget("https://evil.test/m.json", firstHop = false))
        assertFalse(UpdateTrust.trustedRedirectTarget("https://mirror.example.com/m.json", firstHop = false))
    }

    @Test
    fun `cross protocol downgrade redirect is rejected`() {
        // https -> http 的跨协议跳转一律拒绝（即使 host 名字看起来像官方）。
        assertFalse(UpdateTrust.trustedRedirectTarget("http://github.com/o/r/m.json", firstHop = false))
        assertFalse(UpdateTrust.trustedRedirectTarget("http://release-assets.githubusercontent.com/x", firstHop = false))
    }

    @Test
    fun `official official host remains a valid redirect target`() {
        assertTrue(UpdateTrust.trustedRedirectTarget("https://github.com/o/r/m.json", firstHop = false))
        assertTrue(UpdateTrust.trustedRedirectTarget("https://raw.githubusercontent.com/o/r/m.json", firstHop = false))
    }
}
