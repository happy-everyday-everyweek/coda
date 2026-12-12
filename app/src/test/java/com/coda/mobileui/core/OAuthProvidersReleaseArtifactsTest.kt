package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 注册表里的插件体积/摘要必须与上游 Release 的实际产物一致（#924）。
 *
 * [OAuthProviders.registryIssues] 只能验证 `size`/`sha256` 的格式：升级插件时
 * 只改了 `version`、忘了重新导出产物并同步这两个字段，自检照样通过；随包安装
 * 分支根本不读它们，只有少见的下载兜底会在安装时才失败。这里直接拿上游
 * Release API 返回的 `size` 与 `digest` 回比注册表，把「手抄四字段」的漂移
 * 挡在合并前。
 *
 * 联网校验只在 CI（`CODA_VERIFY_PLUGIN_RELEASES=1`）或本地显式开启时运行：
 * 网络不可用、限流、上游 5xx 都按「无法验证」跳过而不是判失败——这些不是注册表
 * 的缺陷；但 Release/tag/附件缺失或 size/sha256 不一致一定失败。
 *
 * 不下载 3MB 的 zip：Release API 的 `size`/`digest` 就是下载路径用来校验的同一组值。
 */
class OAuthProvidersReleaseArtifactsTest {
    @Test
    fun registryMetadataMatchesReleasedArtifacts() {
        assumeTrue(
            "未设置 CODA_VERIFY_PLUGIN_RELEASES=1，跳过联网校验",
            System.getenv("CODA_VERIFY_PLUGIN_RELEASES") == "1",
        )
        val releases =
            try {
                OAuthProviders.all.map { it to fetchRelease(it) }
            } catch (e: IOException) {
                assumeNoException("无法访问 GitHub Release API，跳过联网校验", e)
                return
            }

        val problems = mutableListOf<String>()
        releases.forEach { (provider, release) ->
            val assets = release.optJSONArray("assets")
            if (assets == null) {
                problems += "${provider.id}: Release ${tagOf(provider)} 没有 assets 列表"
                return@forEach
            }
            var matched = false
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") != provider.asset) continue
                matched = true
                val size = asset.optLong("size", -1L)
                val digest = ArtifactDigest.fromReleaseAsset(asset.optString("digest"))
                if (size != provider.size) {
                    problems += "${provider.id}: size 不一致，注册表 ${provider.size}，Release $size"
                }
                if (digest == null) {
                    problems += "${provider.id}: Release 未提供 sha256 digest"
                } else if (!ArtifactDigest.matches(provider.sha256, digest)) {
                    problems += "${provider.id}: sha256 不一致，注册表 ${provider.sha256}，Release $digest"
                }
            }
            if (!matched) {
                val names = (0 until assets.length()).mapNotNull { assets.optJSONObject(it)?.optString("name") }
                problems += "${provider.id}: Release ${tagOf(provider)} 缺少附件 ${provider.asset}（现有：$names）"
            }
        }
        assertTrue("注册表与上游 Release 产物不一致：\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    /** 从生产下载地址取 repo/tag，保证校验的就是应用真正会下载的那一个 Release。 */
    private fun releasePath(provider: OAuthProviders.Provider): Pair<String, String> {
        val download = OAuthProviders.downloadUrl(provider)
        val prefix = "https://github.com/"
        val marker = "/releases/download/"
        assertTrue("插件下载地址不是 GitHub Release 形式：$download", download.startsWith(prefix) && download.contains(marker))
        val path = download.removePrefix(prefix)
        return path.substringBefore(marker) to path.substringAfter(marker).substringBefore('/')
    }

    private fun tagOf(provider: OAuthProviders.Provider): String = releasePath(provider).second

    private fun fetchRelease(provider: OAuthProviders.Provider): JSONObject {
        val (repo, tag) = releasePath(provider)
        val apiUrl = "https://api.github.com/repos/$repo/releases/tags/$tag"
        val conn =
            (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "coda-oauth-registry-test")
                System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }?.let {
                    setRequestProperty("Authorization", "Bearer $it")
                }
            }
        try {
            val code = conn.responseCode
            val text =
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
            if (code == 403 || code == 429) {
                assumeTrue("GitHub API 限流（HTTP $code），跳过联网校验", false)
            }
            if (code in 500..599) {
                assumeTrue("GitHub API 暂时不可用（HTTP $code），跳过联网校验", false)
            }
            assertEquals("GET $apiUrl 失败：HTTP $code $text", 200, code)
            return JSONObject(text)
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
