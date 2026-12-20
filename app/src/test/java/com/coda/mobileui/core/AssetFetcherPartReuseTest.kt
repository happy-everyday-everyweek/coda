package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 跨 `ensure()` 复用已校验分片（#859）。
 *
 * 回归点：下载并校验通过、只因目标被占用/满盘没能就位时，分片必须能被下一次
 * `ensure()` 直接放上线，而不是重新走镜像探测与下载。尤其分块下载路径成功收尾时
 * 不写 sidecar，旧实现下次会从零重下整份内容；复用只看分片本身与 spec。
 */
class AssetFetcherPartReuseTest {
    private fun dir(): File = Files.createTempDirectory("asset-reuse").toFile().apply { deleteOnExit() }

    private fun sha256(content: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(content.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun spec(
        content: String,
        withHash: Boolean = true,
    ): AssetFetcher.Spec =
        AssetFetcher.Spec(
            assetPath = "assets/core/payload.bin",
            remoteUrl = "https://example.invalid/payload.bin",
            sha256 = if (withHash) sha256(content) else null,
            size = content.toByteArray().size.toLong(),
        )

    private fun partOf(
        parent: File,
        target: File,
        content: String,
    ): File =
        File(parent, ResumeState.partNameFor(target.name)).apply {
            writeText(content)
            deleteOnExit()
        }

    @Test
    fun `chunked download part without sidecar is reused instead of downloaded again`() {
        val d = dir()
        val target = File(d, "payload.bin")
        val content = "verified chunked payload"
        // 分块路径成功收尾时不写 sidecar：能否复用不能依赖它。
        val part = partOf(d, target, content)
        assertFalse(File(d, ResumeState.sidecarFor(part).name).exists())

        val outcome = AssetFetcher.reuseVerifiedPart(target, spec(content))

        assertEquals(AssetFetcher.PartReuse.PLACED, outcome)
        assertEquals(content, target.readText())
        assertFalse(part.exists())
    }

    @Test
    fun `reused part removes its sidecar`() {
        val d = dir()
        val target = File(d, "payload.bin")
        val content = "payload"
        val part = partOf(d, target, content)
        val sidecar =
            File(d, ResumeState.sidecarFor(part).name).apply {
                writeText("""{"v":1,"url":"https://example.invalid/payload.bin","done":7,"total":7}""")
                deleteOnExit()
            }

        assertEquals(AssetFetcher.PartReuse.PLACED, AssetFetcher.reuseVerifiedPart(target, spec(content)))
        assertTrue(target.isFile)
        assertFalse(sidecar.exists())
    }

    @Test
    fun `incomplete part is left for resume instead of being used`() {
        val d = dir()
        val target = File(d, "payload.bin")
        val part = partOf(d, target, "verified")

        val outcome = AssetFetcher.reuseVerifiedPart(target, spec("verified chunked payload"))

        assertEquals(AssetFetcher.PartReuse.NONE, outcome)
        assertFalse(target.exists())
        // 断点由 Downloader 续传，不能在这里删掉。
        assertTrue(part.isFile)
        assertEquals("verified", part.readText())
    }

    @Test
    fun `part with wrong content is not reused`() {
        val d = dir()
        val target = File(d, "payload.bin")
        val part = partOf(d, target, "tampered")

        val outcome = AssetFetcher.reuseVerifiedPart(target, spec("payload"))

        assertEquals(AssetFetcher.PartReuse.NONE, outcome)
        assertFalse(target.exists())
        assertTrue(part.isFile)
    }

    @Test
    fun `part is kept when the target still cannot be written`() {
        val d = dir()
        val target = File(d, "occupied").apply { mkdirs() }
        val content = "payload"
        val part = partOf(d, target, content)
        val sidecar =
            File(d, ResumeState.sidecarFor(part).name).apply {
                writeText("""{"v":1,"url":"https://example.invalid/payload.bin","done":7,"total":7}""")
                deleteOnExit()
            }

        val outcome = AssetFetcher.reuseVerifiedPart(target, spec(content))

        assertEquals(AssetFetcher.PartReuse.PLACEMENT_FAILED, outcome)
        // 分片已经校验通过：写不进去是存储问题，保留下来等用户修好后再次复用。
        assertTrue(part.isFile)
        assertEquals(content, part.readText())
        assertTrue(sidecar.isFile)
    }

    @Test
    fun `part is not trusted without a sha256 even when the length matches`() {
        val d = dir()
        val target = File(d, "payload.bin")
        val part = partOf(d, target, "truncated?")
        // 分块分片预分配到全长：只有长度没有哈希时，零洞也能通过长度校验。
        val sizeOnly =
            AssetFetcher.Spec(
                assetPath = "assets/core/payload.bin",
                remoteUrl = "https://example.invalid/payload.bin",
                sha256 = null,
                size = "truncated?".toByteArray().size.toLong(),
            )

        val outcome = AssetFetcher.reuseVerifiedPart(target, sizeOnly)

        assertEquals(AssetFetcher.PartReuse.NONE, outcome)
        assertFalse(target.exists())
        assertTrue(part.isFile)
    }

    /**
     * 复用必须在镜像探测与下载之前发生，否则「第二次 ensure 不重下」只是空话。
     *
     * 本环境没有 Android Context，跑不起真正的 `ensure()`；这条守卫直接读源码，
     * 锁住调用次序：把复用挪到 `GhMirrors.rank`/`Downloader.fetch` 之后即失败。
     */
    @Test
    fun `ensure consults verified part before mirror probing and downloading`() {
        val text = source("app/src/main/java/com/coda/mobileui/core/AssetFetcher.kt")
        assumeTrue("找不到 AssetFetcher 源码，跳过顺序守卫", text != null)
        val body = text!!
        val reuse = body.indexOf("reuseVerifiedPart(target, spec, onLog, cancel)")
        assertTrue("ensure 未调用 reuseVerifiedPart", reuse >= 0)
        assertTrue("复用必须在镜像排序之前", body.indexOf("GhMirrors.rank(") > reuse)
        assertTrue("复用必须在下载之前", body.indexOf("Downloader.fetch(") > reuse)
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
}
