package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 断点 sidecar 的落盘行为（#730、#847）。
 *
 * 纯判定逻辑在 DownloadResumeTest 里；这里只管文件层面：原子替换是否真的生效、
 * 半截 JSON 会不会让下次续传读出错乱的断点、作废时数据与记录是否一起清掉，
 * 以及单连接与分块两条路径是否共用同一份原子写实现（#847）。
 */
class ResumeSidecarTest {
    private fun tmpDir(): File = Files.createTempDirectory("coda-resume").toFile()

    @Test
    fun `写入后能读回同一份记录`() {
        val dir = tmpDir()
        val part = File(dir, "f.part")
        val side = ResumeState.sidecarFor(part)
        val st = ResumeState("https://a/f", 500, 1000, "\"e1\"", "Mon")
        assertTrue(ResumeState.save(side, st))
        assertEquals(st, ResumeState.load(side))
        dir.deleteRecursively()
    }

    @Test
    fun `重复写入覆盖旧记录而不是追加`() {
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        ResumeState.save(side, ResumeState("https://a/f", 100, 1000, "\"e1\"", null))
        ResumeState.save(side, ResumeState("https://a/f", 900, 1000, "\"e1\"", null))
        assertEquals(900L, ResumeState.load(side)?.done)
        // 临时名带纳秒后缀，写完任何一种残留都不该留。
        assertTrue("残留了临时文件：${dir.list()?.toList()}", tempLeftovers(dir).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `saveText 落盘任意文本，供分块记录复用`() {
        // #847：分块记录（schema 2）与单连接记录共用同一个原子写实现。
        // 这里直接走 saveText，确认它不假设文本是单连接 schema。
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        val text = ResumeState.encodeChunks("https://a/f", 10, "\"e1\"", null, ChunkPlan.split(10, 2), listOf(5, 0))
        assertTrue(ResumeState.saveText(side, text))
        assertEquals(text, side.readText())
        // 分块记录能被既有解码器读回，说明写进去的确实是可用的 schema 2。
        assertEquals(2, ResumeState.decodeChunks(side.readText())?.done?.size)
        assertTrue(tempLeftovers(dir).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `saveText 重复写覆盖旧内容且清掉临时文件`() {
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        assertTrue(ResumeState.saveText(side, "first"))
        assertTrue(ResumeState.saveText(side, "second"))
        assertEquals("second", side.readText())
        assertTrue(tempLeftovers(dir).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `saveText 会补建缺失的父目录`() {
        val dir = tmpDir()
        val side = File(File(dir, "nested/deeper"), "f.part.dlstate")
        assertTrue(ResumeState.saveText(side, "x"))
        assertEquals("x", side.readText())
        dir.deleteRecursively()
    }

    @Test
    fun `并发写同一个 sidecar 不会拼出混合记录`() {
        // OCR #847 low：临时名只带 nanoTime 时两次写可能取到同一个值，
        // 两个写者往同一个临时文件里写，rename 出来就是半新半旧的记录。
        // 续传开启时单连接与分块路径共用同一个 sidecar，并发是真会发生的。
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        val a = "a".repeat(4000)
        val b = "b".repeat(4000)
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(8)
        try {
            val tasks =
                (0 until 64).map { i ->
                    java.util.concurrent.Callable { ResumeState.saveText(side, if (i % 2 == 0) a else b) }
                }
            pool.invokeAll(tasks).forEach { assertTrue(it.get()) }
        } finally {
            pool.shutdownNow()
        }
        // 结果必须恰好是某一次的完整内容，不能是两次写入的混合。
        val got = side.readText()
        assertTrue("写出来的既不是 a 也不是 b，长度=${got.length}", got == a || got == b)
        assertTrue(tempLeftovers(dir).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `临时名在每次写入之间唯一`() {
        // 并发用例靠时序碰运气，这条直接钉住不变量本身：同一 sidecar 连续取两次
        // 临时名必须不同。只带 nanoTime 时这一条最容易回归（两次调用可能同值），
        // 而一旦相同，两个写者就会往同一个临时文件里写。
        val side = ResumeState.sidecarFor(File("/tmp/x/f.part"))
        val names = (0 until 200).map { ResumeState.tempFor(side).name }
        assertEquals("临时名出现重复：${names.groupBy { it }.filter { it.value.size > 1 }.keys }", names.size, names.toSet().size)
        names.forEach {
            assertTrue("临时名必须以 .tmp 结尾：$it", it.endsWith(".tmp"))
            assertTrue("临时名必须由 sidecar 名派生：$it", it.startsWith(side.name + "."))
        }
    }

    @Test
    fun `临时名不能只靠 nanoTime`() {
        // 上一条靠实际调用比对，但 nanoTime 在单线程连续调用里几乎不会重复，
        // 靠采样测不出回归（实测把后缀退回 nanoTime-only 仍然全绿）。
        // 这里直接读源码，要求后缀带上 UUID 这类强唯一来源。
        val source = sourceFile("app/src/main/java/com/coda/mobileui/core/DownloadResume.kt")
        assumeTrue("找不到 DownloadResume.kt 源码，跳过源码级守卫", source != null)
        val code = stripComments(source!!.readText())
        val tempForBody =
            code
                .substringAfter("internal fun tempFor(sidecar: File): File =", "")
                .substringBefore("}\n\n", "")
        assertTrue("找不到 tempFor 实现，守卫需要更新", tempForBody.isNotEmpty())
        assertTrue(
            "临时名后缀又变回只靠 nanoTime 了，并发写者会撞到同一个临时文件：$tempForBody",
            tempForBody.contains("UUID.randomUUID()"),
        )
    }

    @Test
    fun `改名失败时保留旧记录而不是就地截断`() {
        // OCR #847 high/medium：copyTo(overwrite=true) 会一边读一边把还合法的旧记录
        // 截断重写，中途失败就留下半截 JSON。这里把 sidecar 变成一个非空目录，
        // 任何「替换成文件」的路径都必然失败，用来确认旧内容仍在、返回值是 false。
        val dir = tmpDir()
        val side = File(dir, "f.part.dlstate")
        side.mkdirs()
        val keep = File(side, "keep.txt")
        keep.writeText("old")
        assertFalse(ResumeState.saveText(side, "new"))
        assertTrue("旧目录被就地改写了", keep.isFile)
        assertEquals("old", keep.readText())
        assertTrue(tempLeftovers(dir).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `saveText 写不进去时返回 false 而不是抛异常`() {
        // 父路径被一个普通文件占住，mkdirs 必然失败：调用方（Downloader 的
        // saveState）靠返回值记日志，不能让它抛出去打断下载收尾。
        val dir = tmpDir()
        val blocker = File(dir, "blocked")
        blocker.writeText("not a directory")
        val side = File(blocker, "f.part.dlstate")
        assertFalse(ResumeState.saveText(side, "x"))
        dir.deleteRecursively()
    }

    @Test
    fun `侧车原子写只有一份实现`() {
        // #847 的验收：仓库里只剩一份侧车原子写实现。
        // 这条守卫直接读源码——Downloader 再抄一份「临时文件 → 改名 → 失败重试」，
        // 两处就会重新开始各自演化（例如只有一侧加了 fsync）。
        val source = sourceFile("app/src/main/java/com/coda/mobileui/core/Downloader.kt")
        assumeTrue("找不到 Downloader.kt 源码，跳过源码级守卫", source != null)
        val code = stripComments(source!!.readText())
        val duplicated =
            listOf(
                "renameTo(sidecar)",
                "copyTo(sidecar",
                "sidecar.name + \".tmp\"",
            ).filter { code.contains(it) }
        assertEquals(
            "Downloader 又自己写了一份侧车原子替换，请改用 ResumeState.saveText",
            emptyList<String>(),
            duplicated,
        )
    }

    @Test
    fun `改名成功后必须 fsync 父目录`() {
        // OCR #847 medium：只 fsync 临时文件的数据块，改名产生的目录项还没落盘。
        // 掉电后目录项可能仍指向旧记录，断点悄悄回退、只能整份重下。
        // fsync 本身在单测里无法观察，所以直接读源码，要求成功分支里调用了 syncDir。
        val source = sourceFile("app/src/main/java/com/coda/mobileui/core/DownloadResume.kt")
        assumeTrue("找不到 DownloadResume.kt 源码，跳过源码级守卫", source != null)
        val code = stripComments(source!!.readText())
        val successBranch =
            code
                .substringAfter("if (tmp.renameTo(sidecar) || moveAtomically(tmp, sidecar)) {", "")
                .substringBefore("} else {", "")
        assertTrue("找不到改名成功分支，守卫需要更新", successBranch.isNotEmpty())
        assertTrue(
            "改名成功后没有 fsync 父目录，掉电后目录项可能还指向旧记录：$successBranch",
            successBranch.contains("syncDir("),
        )
    }

    /** 目录里残留的原子写临时文件。 */
    private fun tempLeftovers(dir: File): List<String> =
        dir
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { it.endsWith(".tmp") }

    /** 去掉注释再断言：说明性注释里出现被禁字面量不算重复实现。 */
    private fun stripComments(text: String): String =
        text
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lineSequence()
            .joinToString("\n") { it.substringBefore("//") }

    /** 从当前工作目录向上找仓库里的源码文件：单测的工作目录随构建方式变化。 */
    private fun sourceFile(relative: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun `半截 JSON 读不出记录而不是抛异常`() {
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        side.writeText("""{"v":1,"url":"https://a/f","done":5""")
        assertNull(ResumeState.load(side))
        dir.deleteRecursively()
    }

    @Test
    fun `结构版本不符的旧记录直接作废`() {
        val dir = tmpDir()
        val side = ResumeState.sidecarFor(File(dir, "f.part"))
        side.writeText("""{"v":99,"url":"https://a/f","done":5,"total":10}""")
        assertNull(ResumeState.load(side))
        dir.deleteRecursively()
    }

    @Test
    fun `文件不存在时读为 null`() {
        val dir = tmpDir()
        assertNull(ResumeState.load(ResumeState.sidecarFor(File(dir, "missing.part"))))
        dir.deleteRecursively()
    }

    @Test
    fun `作废同时清掉数据与记录`() {
        val dir = tmpDir()
        val part = File(dir, "f.part")
        part.writeText("bytes")
        val side = ResumeState.sidecarFor(part)
        ResumeState.save(side, ResumeState("https://a/f", 5, 10, "\"e1\"", null))
        ResumeState.discard(part, side)
        assertFalse(part.exists())
        assertFalse(side.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `sidecar 与临时文件同目录且名字由临时名派生`() {
        val part = File("/tmp/x/update.apk.abcd1234.part")
        val side = ResumeState.sidecarFor(part)
        assertEquals(part.parentFile, side.parentFile)
        assertTrue(side.name.startsWith(part.name))
        assertFalse(side.name == part.name)
    }

    @Test
    fun `确定性临时名可与 sidecar 配对定位`() {
        val dir = tmpDir()
        val name = ResumeState.partNameFor("update.apk")
        val part = File(dir, name)
        part.writeText("half")
        val side = ResumeState.sidecarFor(part)
        ResumeState.save(side, ResumeState("https://a/f", 4, 100, "\"e1\"", null))
        // 模拟重启：只凭目标名重新推导出同样的路径，能读回断点。
        val again = File(dir, ResumeState.partNameFor("update.apk"))
        assertEquals(part.absolutePath, again.absolutePath)
        assertNotNull(ResumeState.load(ResumeState.sidecarFor(again)))
        dir.deleteRecursively()
    }
}
