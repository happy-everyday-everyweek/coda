package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 斜杠命令最近使用的存储编解码（#980）。
 *
 * 旧版本把命令用逗号拼接，含逗号的命令无法反向还原；JSON 格式用来止住新增数据
 * 的损坏，旧值则只在迁移时按逗号读一次。
 */
class SlashRecentCodecTest {
    @Test
    fun decodeJsonArrayKeepsCommaInsideCommand() {
        val raw = """["git commit,amend","review"]"""
        assertEquals(listOf("git commit,amend", "review"), SlashRecentCodec.decode(raw))
    }

    @Test
    fun decodeLegacyCommaList() {
        assertEquals(listOf("compact", "review"), SlashRecentCodec.decode("compact,review"))
    }

    @Test
    fun decodeLegacySingleCommand() {
        assertEquals(listOf("compact"), SlashRecentCodec.decode("compact"))
    }

    @Test
    fun decodeMalformedJsonLikeLegacyValueIsNotDropped() {
        // 旧命令名恰好以 [ 开头时，JSON 解析会失败；此时必须退回逗号格式，
        // 不能像旧实现那样直接返回空列表。没有引号就不算损坏的 JSON，不上报。
        var reported = 0
        assertEquals(listOf("[broken"), SlashRecentCodec.decode("[broken") { reported++ })
        assertEquals(0, reported)
    }

    @Test
    fun decodeLegacyCommaValueIsSplitOnce() {
        // 旧格式本身不可区分：这里钉住迁移语义，避免以后误以为能还原。
        assertEquals(listOf("a", "b"), SlashRecentCodec.decode("a,b"))
    }

    @Test
    fun decodeBlankReturnsEmpty() {
        assertEquals(emptyList<String>(), SlashRecentCodec.decode(null))
        assertEquals(emptyList<String>(), SlashRecentCodec.decode(""))
        assertEquals(emptyList<String>(), SlashRecentCodec.decode("   "))
    }

    @Test
    fun decodeTrimsFiltersDedupesAndCaps() {
        val raw = """[" a ","", "a", "b", "c", "d", "e", "f"]"""
        assertEquals(listOf("a", "b", "c", "d", "e"), SlashRecentCodec.decode(raw))
    }

    @Test
    fun encodeProducesJsonAndRoundTripsCommaCommand() {
        val items = listOf("git commit,amend", "review")
        val encoded = SlashRecentCodec.encode(items)
        assertEquals("""["git commit,amend","review"]""", encoded)
        assertEquals(items, SlashRecentCodec.decode(encoded))
    }

    @Test
    fun encodeDedupesAndCapsAtFive() {
        val encoded = SlashRecentCodec.encode(listOf("a", "a", "b", "c", "d", "e", "f"))
        assertEquals("""["a","b","c","d","e"]""", encoded)
    }

    @Test
    fun decodeCorruptJsonReportsFallbackAndKeepsEntries() {
        // OCR #979：损坏的 JSON 不能静默吞掉。截断值既要回调调用方留痕，
        // 也要尽量保住原有记录（这里走旧逗号格式抢救，不能返回空列表）。
        var reported: String? = null
        val raw = "[\"alpha\",\"beta\""
        val items = SlashRecentCodec.decode(raw) { reported = it }
        assertEquals(raw, reported)
        assertTrue(items.isNotEmpty())
    }

    @Test
    fun decodeValidJsonDoesNotReportCorruption() {
        var reported = 0
        val items = SlashRecentCodec.decode("""["alpha","beta"]""") { reported++ }
        assertEquals(listOf("alpha", "beta"), items)
        assertEquals(0, reported)
    }

    @Test
    fun decodeLegacyCommaListDoesNotReportCorruption() {
        // 旧逗号格式本来就不是 JSON，迁移时不该被当成损坏的 JSON 上报。
        var reported = 0
        assertEquals(listOf("compact", "review"), SlashRecentCodec.decode("compact,review") { reported++ })
        assertEquals(0, reported)
    }
}
