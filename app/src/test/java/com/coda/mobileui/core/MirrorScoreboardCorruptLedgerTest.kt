package com.coda.mobileui.core

import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 镜像账本损坏后的自愈（#939）。
 *
 * `record()` 自 #762 起就是「备份成功→清掉损坏原件→从空表继续」，`load()` 原先
 * 只备份不清理：`backupCorrupt()` 第二次起变成 no-op，于是每次 load 都在同一份
 * 坏文件上重复解析失败、按空表返回，读多写少的流程里历史看起来永久丢失。
 *
 * 这里用临时目录冒充 `filesDir`，直接跑真实的 `load()` / `record()`，
 * 锁住三件事：坏文件被清掉、`.corrupt` 副本保住内容、清理后记账能重新落盘并被读出。
 */
class MirrorScoreboardCorruptLedgerTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("mirrorscoreboard").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** 只实现 filesDir 的 Context：账本读写只用到这一个入口。 */
    private fun ctx(): ContextWrapper =
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = dir
        }

    private fun ledger(): File = File(dir, "mirror_scores.json")

    private fun backup(): File = File(dir, "mirror_scores.json.corrupt")

    @Test
    fun `corrupt ledger is backed up and removed so later loads stop failing`() {
        val ctx = ctx()
        ledger().writeText("{ this is not json")

        assertTrue("坏账本只能按空表返回，不能让下载流程失败", MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI).isEmpty())

        assertEquals("损坏内容必须留在 .corrupt 副本里可手工恢复", "{ this is not json", backup().readText())
        assertFalse("清掉损坏原件，否则每次 load 都在同一份坏文件上重复解析失败", ledger().isFile)

        // 第二次 load：没有坏文件可读，不再走失败分支，也不会重复备份。
        assertTrue(MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI).isEmpty())
        assertTrue(MirrorScoreboard.load(ctx, MirrorScoreboard.Net.CELLULAR).isEmpty())
        assertEquals("已有备份时保留最早那份，内容不能被后续流程改写", "{ this is not json", backup().readText())
    }

    @Test
    fun `recording after healing is readable again`() {
        val ctx = ctx()
        // 半截 JSON：旧账本被写坏后的典型形态（readText 能过，JSONObject 解析失败）。
        val truncated = """{"wifi":{"ghproxy":{"verified":2"""
        ledger().writeText(truncated)

        MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI)
        assertFalse("load 自己就要把损坏原件清掉，不能指望下一次 record 来兜底", ledger().isFile)

        // 清理后 record 从空表重建账本：这正是 issue 说的「读多写少」场景下必须能自愈的那一步。
        MirrorScoreboard.record(ctx, MirrorScoreboard.Net.WIFI, "ghproxy", MirrorScoreboard.Outcome.VERIFIED, bytes = 1024, elapsedMs = 512)
        val history = MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI)
        assertEquals(1, history["ghproxy"]?.verified)
        assertEquals("损坏内容只能进 .corrupt，不能被当成有效历史读出", truncated, backup().readText())
    }

    @Test
    fun `healthy ledger is left untouched`() {
        val ctx = ctx()
        ledger().writeText("""{"wifi":{"ghproxy":{"verified":3,"okBytes":3000,"okMs":1000}}}""")

        val history = MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI)

        assertEquals(3, history["ghproxy"]?.verified)
        assertTrue("能解析的账本不能被当成损坏文件处理", ledger().isFile)
        assertFalse("没坏就不该产生 .corrupt 备份", backup().exists())
    }

    /**
     * 权重字段坏值（负数 / 0）必须按缺失处理（回退到 0），让评分回退到原始次数口径，
     * 而不是把坏值当有效权重参与折算（#858）。
     * （NaN / Infinity 无法以合法 JSON 落盘——org.json 解析即拒——weightOf 的 isFinite
     * 防御覆盖内存中误存这类坏值的情况。）
     */
    @Test
    fun `bad weight values fall back to zero so scoring uses raw counts`() {
        val ctx = ctx()
        // 负权重与 0 权重都是合法 JSON，但都不是有效权重（weightOf 只接受 >0 的有限值）。
        ledger().writeText(
            """{"wifi":{"ghproxy":{"verified":5,"verifiedWeight":-3.0,
                "hashFailed":2,"hashFailedWeight":0.0,
                "failed":1,"failedWeight":-0.5}}}""",
        )

        val stat = MirrorScoreboard.load(ctx, MirrorScoreboard.Net.WIFI)["ghproxy"]

        assertEquals("负权重必须回退到 0，评分走原始次数口径", 0.0, stat?.verifiedWeight ?: 0.0, 1e-9)
        assertEquals("0 权重等同于缺失", 0.0, stat?.hashFailedWeight ?: 0.0, 1e-9)
        assertEquals("负权重必须回退到 0", 0.0, stat?.failedWeight ?: 0.0, 1e-9)
        // 原始次数仍被读出，评分不会因坏权重丢掉历史。
        assertEquals(5, stat?.verified)
        assertEquals(2, stat?.hashFailed)
        assertEquals(1, stat?.failed)
    }
}
