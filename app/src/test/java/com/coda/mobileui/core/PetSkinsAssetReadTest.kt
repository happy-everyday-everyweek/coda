package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 内置 manifest 的读取路径（#921）。
 *
 * 两件事必须同时成立：
 *  1. 读取有上限——超过 MAX_MANIFEST_BYTES 立刻失败，不能先把整份资产物化进内存；
 *  2. 读出来的字节要按 UTF-8 解码成真正的文本——内置 manifest 的 title 是中文，
 *     按字节当字符拼会解出乱码，把字节数组整个 append 进 StringBuilder 更会变成
 *     `[B@1a2b3c` 这样的标识串，导致所有内置皮肤解析失败。
 */
class PetSkinsAssetReadTest {
    private val limit = 1 shl 20

    private fun payload(size: Int): ByteArray = ByteArray(size) { 'a'.code.toByte() }

    /** 记录实际被读走多少字节，用来证明超限时没有把整份资产读进来。 */
    private class CountingStream(
        private val body: ByteArray,
    ) : InputStream() {
        var consumed = 0
            private set
        private var pos = 0

        override fun read(): Int = if (pos < body.size) body[pos++].toInt() and 0xff else -1

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (pos >= body.size) return -1
            val n = minOf(len, body.size - pos)
            System.arraycopy(body, pos, b, off, n)
            pos += n
            consumed = pos
            return n
        }
    }

    @Test
    fun assetWithinLimitIsReadVerbatim() {
        val text = "{\"name\":\"clawd\",\"title\":\"小鲸 Deepy\"}"
        val body = text.toByteArray(Charsets.UTF_8)
        val got = PetSkins.readBoundedUtf8(ByteArrayInputStream(body), limit, "pet/probe.json")
        assertEquals(text, got)
    }

    /** 上限按字节算，不是按字符：多字节内容也要计入。 */
    @Test
    fun limitCountsBytesNotCharacters() {
        val body = "鲸".repeat(4).toByteArray(Charsets.UTF_8) // 12 字节 / 4 字符
        assertEquals(12, body.size)
        // 12 字节的上限正好装得下 4 个汉字；若按字符数当上限，9 也会被误判为够用。
        assertEquals("鲸".repeat(4), PetSkins.readBoundedUtf8(ByteArrayInputStream(body), 12, "pet/x.json"))
        try {
            PetSkins.readBoundedUtf8(ByteArrayInputStream(body), 11, "pet/x.json")
            fail("11 字节的上限装不下 12 字节内容")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("pet/x.json"))
        }
    }

    @Test
    fun assetExactlyAtLimitIsAccepted() {
        val body = payload(limit)
        assertEquals(limit, PetSkins.readBoundedUtf8(ByteArrayInputStream(body), limit, "pet/probe.json").length)
    }

    @Test
    fun assetOneByteOverLimitIsRejected() {
        try {
            PetSkins.readBoundedUtf8(ByteArrayInputStream(payload(limit + 1)), limit, "pet/probe.json")
            fail("超过上限的内置资产必须抛 IOException")
        } catch (e: IOException) {
            assertTrue("错误信息应指出超限路径：${e.message}", e.message.orEmpty().contains("pet/probe.json"))
        }
    }

    /** 上限必须在读完之前生效，否则膨胀资产仍会先被整份读进内存——这正是 #921 要防的 OOM。 */
    @Test
    fun oversizeIsRejectedWithoutReadingTheWholeAsset() {
        val huge = payload(limit * 4)
        val stream = CountingStream(huge)
        try {
            PetSkins.readBoundedUtf8(stream, limit, "pet/probe.json")
            fail("超大内置资产必须被拒绝")
        } catch (e: IOException) {
            // 把异常本身也带进断言消息：失败时既能看到读了多少，也能看到中止原因。
            assertTrue(
                "应在读完前中止（${e.message}），实际读取 ${stream.consumed} B / ${huge.size} B",
                stream.consumed < huge.size,
            )
            assertTrue("最多只该读到上限加一个缓冲块，实际 ${stream.consumed} B", stream.consumed <= limit + 8192)
        }
    }

    @Test
    fun customFingerprintHashesBytesButSkipsOversizeFiles() {
        val file = File.createTempFile("pet", ".json")
        try {
            val original = payload(limit)
            file.writeBytes(original)
            assertEquals(original.contentHashCode(), PetSkins.fingerprintContent(file))
            original[limit - 1] = -1
            file.writeBytes(original)
            assertEquals(original.contentHashCode(), PetSkins.fingerprintContent(file))
            file.appendBytes(byteArrayOf(0))
            assertNull(PetSkins.fingerprintContent(file))
            // 模拟 stat 后文件变大：即便长度检查落空，也要在读取过程中截住。
            val growing =
                object : File(file.path) {
                    override fun length(): Long = 1L
                }
            try {
                PetSkins.fingerprintContent(growing)
                fail("检查文件长度后仍要限制实际读取量")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains(file.name))
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun disappearingAndGrowingFilesDoNotAbortOtherFingerprints() {
        val dir = java.nio.file.Files.createTempDirectory("pet-signature").toFile()
        try {
            val missing = File(dir, "a.json")
            val growing =
                object : File(dir, "b.json") {
                    override fun length(): Long = 1L
                }
            growing.writeBytes(payload(limit + 1))
            val valid = File(dir, "c.json").apply { writeText("小鲸") }
            val files = arrayOf(missing, growing, valid)
            val first = PetSkins.signatureOf(files)
            assertTrue(first.endsWith(":" + "小鲸".toByteArray().contentHashCode()))
            // 其他文件仍能检测到等长、同时间戳的内容变化，出错的文件恢复后也会重新解析。
            val modified = valid.lastModified()
            valid.writeText("小芽")
            assertTrue(valid.setLastModified(modified))
            val second = PetSkins.signatureOf(files)
            assertTrue(first != second)
            missing.writeText("{}")
            growing.writeText("{}")
            assertTrue(second != PetSkins.signatureOf(files))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------- 真实内置资产（回归 #921）

    /** 从测试工作目录往上找仓库根，定位打包用的 assets/pet。 */
    private fun builtinPetDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/assets/pet")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        throw IllegalStateException("找不到 app/src/main/assets/pet，工作目录=${System.getProperty("user.dir")}")
    }

    /**
     * 回归 #921：七份内置 manifest 必须都能从资产字节还原成可解析的文本。
     *
     * 这条用例在「把 ByteArray append 进 StringBuilder」的实现下必失败：
     * 读出来的是 `[B@…`，PetSkin.fromJson 直接抛 JSONException；在「逐字节当字符」
     * 的实现下同样失败，因为中文 title 会被拆成乱码。
     */
    @Test
    fun everyBuiltinAssetParsesFromItsBytes() {
        val dir = builtinPetDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()
        assertTrue("内置皮肤资产缺失：$dir", files.isNotEmpty())
        assertEquals("内置形象数量与 BUILTIN 不一致", 7, files.size)
        for (file in files) {
            val text =
                file.inputStream().use { PetSkins.readBoundedUtf8(it, limit, "pet/${file.name}") }
            // 读回文本必须与原文件字节完全一致（UTF-8 往返无损）。
            assertEquals(file.name, file.readText(), text)
            val skin = PetSkin.fromJson(text)
            assertEquals(file.name, file.nameWithoutExtension, skin.id)
            assertTrue("${file.name} 的 title 不该是空串", skin.title.isNotEmpty())
        }
    }

    /** 中文 title 是 UTF-8 解码是否正确的活证据：按字节当字符拼会解成乱码。 */
    @Test
    fun builtinTitlesSurviveUtf8Decoding() {
        val dir = builtinPetDir()
        val titles =
            dir
                .listFiles { f -> f.isFile && f.name.endsWith(".json") }
                .orEmpty()
                .sortedBy { it.name }
                .associate { file ->
                    val text = file.inputStream().use { PetSkins.readBoundedUtf8(it, limit, file.name) }
                    file.nameWithoutExtension to PetSkin.fromJson(text).title
                }
        assertEquals("小鲸 Deepy", titles["deepy"])
        assertEquals("团子 Mochi", titles["mochi"])
        assertEquals("小芽 Sprig", titles["sprig"])
        assertEquals("啾啾 Peep", titles["peep"])
        assertEquals("刺球 Bristle", titles["bristle"])
        assertEquals("鲸娘", titles["whalegirl"])
        // clawd 在 manifest 里没写 title，由 PetSkins 的 TITLE_OVERRIDE 补成 Clawd。
        assertEquals("clawd", titles["clawd"])
    }

    /** 真实资产的体量远低于上限：上限不该误伤正常打包。 */
    @Test
    fun builtinAssetsAreFarBelowTheLimit() {
        val dir = builtinPetDir()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { file ->
            assertTrue("${file.name} 有 ${file.length()} B，已接近上限 $limit", file.length() < limit)
        }
    }
}
