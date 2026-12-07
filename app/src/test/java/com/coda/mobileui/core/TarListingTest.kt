package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tar 详细列表的解析。
 *
 * 覆盖三类真实会踩的坑：`./` 前缀导致路径对不上、名字含空格或引号被 trim 掉、
 * 以及大小与时间恒为 0 让列表全显示「0 B / 1970」。
 */
class TarListingTest {
    @Test
    fun `plain file line yields size and mtime`() {
        val m = TarListing.parseLine("-rw-r--r-- 0/0  1234 2024-05-06 07:08 src/main.kt")
        requireNotNull(m)
        assertEquals("src/main.kt", m.path)
        assertFalse(m.isDir)
        assertEquals(1234L, m.size)
        assertTrue(m.modifiedAt > 0L)
    }

    @Test
    fun `directory line is marked as dir with zero size`() {
        val m = TarListing.parseLine("drwxr-xr-x 0/0  0 2024-05-06 07:08 src/")
        requireNotNull(m)
        assertTrue(m.isDir)
        assertEquals("src", m.path)
        assertEquals(0L, m.size)
    }

    @Test
    fun `dot slash prefix is stripped so paths round trip`() {
        val m = TarListing.parseLine("-rw-r--r-- 0/0  10 2024-05-06 07:08 ./sub/a.txt")
        requireNotNull(m)
        assertEquals("sub/a.txt", m.path)
        assertEquals("sub/a.txt", TarListing.normalizePath("./sub/a.txt"))
        assertEquals("a.txt", TarListing.normalizePath("././a.txt"))
    }

    @Test
    fun `root entry itself is skipped`() {
        assertNull(TarListing.parseLine("drwxr-xr-x 0/0  0 2024-05-06 07:08 ./"))
    }

    @Test
    fun `spaces and quotes inside the name are preserved`() {
        val m = TarListing.parseLine("-rw-r--r-- 0/0  5 2024-05-06 07:08 my \"file\" name.txt")
        requireNotNull(m)
        assertEquals("my \"file\" name.txt", m.path)
    }

    @Test
    fun `symlink target is not part of the member name`() {
        val m = TarListing.parseLine("lrwxrwxrwx 0/0  0 2024-05-06 07:08 bin/sh -> /bin/busybox")
        requireNotNull(m)
        assertEquals("bin/sh", m.path)
    }

    @Test
    fun `c style escapes are unescaped`() {
        assertEquals("a\tb", TarListing.unescape("a\\tb"))
        assertEquals("a\nb", TarListing.unescape("a\\nb"))
        assertEquals("a\\b", TarListing.unescape("a\\\\b"))
        assertEquals("plain", TarListing.unescape("plain"))
    }

    @Test
    fun `crlf line ending is trimmed but trailing space in name is kept`() {
        val m = TarListing.parseLine("-rw-r--r-- 0/0  1 2024-05-06 07:08 name \r")
        requireNotNull(m)
        assertEquals("name ", m.path)
    }

    @Test
    fun `non verbose output is rejected instead of guessed`() {
        assertNull(TarListing.parseLine("src/main.kt"))
        assertNull(TarListing.parseLine(""))
        assertNull(TarListing.parseLine("   "))
    }

    @Test
    fun `unparsable timestamp falls back to zero`() {
        assertEquals(0L, TarListing.parseStamp("not-a-date"))
        assertEquals(0L, TarListing.parseStamp(""))
    }

    @Test
    fun `member path and directory base use the same form`() {
        // 列表剥了 ./，导航用的 base 也必须剥，否则进入子目录后永远匹配不上。
        val m = TarListing.parseLine("-rw-r--r-- 0/0  1 2024-05-06 07:08 ./sub/deep/a.txt")
        requireNotNull(m)
        val base = TarListing.normalizePath("sub") + "/"
        assertTrue(m.path.startsWith(base))
        assertEquals("deep/a.txt", m.path.removePrefix(base))
    }

    @Test
    fun `hard link whose name contains the separator is rejected instead of truncated`() {
        // OCR #928：成员名可以合法含 " link to "，此时整行有两个分隔符，无法无歧义切分。
        // 旧实现按首个截断，把 `notes link to draft.txt` 读成 `notes`，提取时指向错误成员。
        // 这一行是 GNU tar 1.34 对同名硬链接的真实输出。
        val ambiguous =
            "hrw-r--r-- 0/0               0 2023-11-15 06:13 notes link to draft.txt link to draft.txt"
        assertNull(TarListing.parseLine(ambiguous))
        // 与 parseLink（#792）同一结论：两条路径都 fail-closed。
        assertNull(TarListing.parseLink(ambiguous))
    }

    @Test
    fun `hard link without ambiguity still yields the member name`() {
        val line = "hrw-r--r-- 0/0               0 2023-11-15 06:13 plain-hard.txt link to draft.txt"
        val m = TarListing.parseLine(line)
        requireNotNull(m)
        assertEquals("plain-hard.txt", m.path)
        val link = TarListing.parseLink(line)
        requireNotNull(link)
        assertEquals(m.path, link.path)
        assertEquals("draft.txt", link.target)
    }

    @Test
    fun `ambiguous hard link is skipped while the rest of the listing survives`() {
        // 一个无法无歧义切分的条目不能连累整份列表：只有它被跳过。
        val listing =
            listOf(
                "-rw-r--r-- 0/0               5 2023-11-15 06:13 draft.txt",
                "hrw-r--r-- 0/0               0 2023-11-15 06:13 notes link to draft.txt link to draft.txt",
                "hrw-r--r-- 0/0               0 2023-11-15 06:13 plain-hard.txt link to draft.txt",
            )
        assertEquals(
            listOf("draft.txt", "plain-hard.txt"),
            listing.mapNotNull { TarListing.parseLine(it)?.path },
        )
    }

    @Test
    fun `hard link name containing an arrow keeps the whole name`() {
        // GNU tar 1.34 对名为 `notes -> draft.txt` 的硬链接的真实输出。
        // 旧实现对 l/h 行一律先按 " -> " 截断，硬链接名会被切成 `notes`；
        // 硬链接的分隔符只有 " link to "，" -> " 属于名字本身。
        val line = "hrw-r--r-- 0/0               0 2023-11-15 06:13 notes -> draft.txt link to draft.txt"
        val m = TarListing.parseLine(line)
        requireNotNull(m)
        assertEquals("notes -> draft.txt", m.path)
        val link = TarListing.parseLink(line)
        requireNotNull(link)
        assertEquals("notes -> draft.txt", link.path)
        assertEquals("draft.txt", link.target)
    }

    @Test
    fun `symlink line with several arrows is rejected instead of truncated`() {
        // 符号链接同一套歧义检查：`x -> a/b -> ../../evil` 按首个箭头切会读成看似安全的目标。
        val line = "lrwxrwxrwx 0/0 0 2023-11-15 06:13 x -> a/b -> ../../evil"
        assertNull(TarListing.parseLine(line))
        assertNull(TarListing.parseLink(line))
    }
}
