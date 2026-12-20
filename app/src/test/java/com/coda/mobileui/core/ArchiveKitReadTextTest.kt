package com.coda.mobileui.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 读取压缩包内文本时的字节上限：按字节算，超一点就拒绝，不能先读进内存再判断。 */
class ArchiveKitReadTextTest {
    private lateinit var tmp: File
    private lateinit var zip: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("archive").toFile()
        zip = File(tmp, "sample.zip")
        ZipOutputStream(FileOutputStream(zip)).use { out ->
            out.putNextEntry(ZipEntry("big.txt"))
            out.write(ByteArray(4096) { 'a'.code.toByte() })
            out.closeEntry()
            out.putNextEntry(ZipEntry("small.txt"))
            out.write("hello".toByteArray())
            out.closeEntry()
        }
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    @Test
    fun refusesEntryLargerThanTheByteLimit() {
        assertNull(ArchiveKit.readZipText(zip, "big.txt", 1024))
    }

    @Test
    fun readsEntryWithinTheLimit() {
        assertEquals("hello", ArchiveKit.readZipText(zip, "small.txt", 1024))
    }

    /**
     * 包本身打不开（损坏/截断）必须留下失败指纹（OCR #914）。
     *
     * 与 listZip 同口径：否则 unavailableReason 继续报「可读」，而每次 readText 都返回
     * null，调用方按 null 的既有含义提示「文件过大」——把一个坏包说成文件太大。
     */
    @Test
    fun corruptArchiveMarksReadFailure() {
        val corrupt = File(tmp, "corrupt.zip")
        corrupt.writeBytes(ByteArray(64) { 0x5a })
        assertNull("坏包读不出内容", ArchiveKit.readZipText(corrupt, "a.txt", 1024))
        assertNotNull(
            "坏包要记指纹，否则 unavailableReason 仍报可读",
            ArchiveKit.unavailableReason(corrupt, null),
        )
    }

    /** 截断的包（中央目录缺失）同样属于「包打不开」，不能当成成员缺失。 */
    @Test
    fun truncatedArchiveMarksReadFailure() {
        val truncated = File(tmp, "truncated.zip")
        truncated.writeBytes(zip.readBytes().let { it.copyOf(it.size / 2) })
        assertNull(ArchiveKit.readZipText(truncated, "small.txt", 1024))
        assertNotNull(ArchiveKit.unavailableReason(truncated, null))
    }

    /**
     * 成员缺失与超上限是「包可读、这个成员读不出来」，不得污染失败指纹。
     *
     * 否则打开一个大文件或点错条目之后，整个包会被标成「读取失败」。
     */
    @Test
    fun missingMemberAndOversizeEntryKeepArchiveReadable() {
        assertNull(ArchiveKit.readZipText(zip, "missing.txt", 1024))
        assertNull(ArchiveKit.unavailableReason(zip, null))
        assertNull(ArchiveKit.readZipText(zip, "big.txt", 1024))
        assertNull(ArchiveKit.unavailableReason(zip, null))
    }

    /** 成功读取要清掉旧的失败指纹，包修好后不能一直报「读取失败」。 */
    @Test
    fun successfulReadClearsPreviousFailure() {
        val flaky = File(tmp, "flaky.zip")
        val good = zip.readBytes()
        // 失败指纹的 key 是「路径 + 长度 + 修改时间」：这里破坏包内容但保持长度与
        // 修改时间不变，确保清除逻辑真的被验证到，而不是靠 key 变化蒙混过关。
        val stamp = 1_700_000_000_000L
        val broken = good.copyOf().also { it[it.size - 22] = 0 }
        flaky.writeBytes(broken)
        flaky.setLastModified(stamp)
        assertNull(ArchiveKit.readZipText(flaky, "small.txt", 1024))
        assertNotNull(ArchiveKit.unavailableReason(flaky, null))
        flaky.writeBytes(good)
        flaky.setLastModified(stamp)
        assertEquals("hello", ArchiveKit.readZipText(flaky, "small.txt", 1024))
        assertNull("读取成功后旧指纹要清掉", ArchiveKit.unavailableReason(flaky, null))
    }

    @Test
    fun tarMembersThatLookLikeOptionsAreRejected() {
        assertTrue(ArchiveKit.isSafeMember("logs/app.log"))
        assertFalse(ArchiveKit.isSafeMember("--checkpoint-action=exec=sh"))
        assertFalse(ArchiveKit.isSafeMember("-T/etc/passwd"))
        assertFalse(ArchiveKit.isSafeMember("a\nb"))
        assertFalse(ArchiveKit.isSafeMember(""))
    }
}
