package com.coda.mobileui.core

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupSymlinkValidationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private val linuxVersion get() = ctx.assets.open("linux/version.txt").use { it.readBytes() }

    @Before
    fun clean() {
        BackupRollback.discard(ctx)
    }

    @After
    fun tearDown() {
        BackupRollback.discard(ctx)
    }

    private fun stagedLinks(
        line: String,
        vararg files: String,
    ): DataBackup.StagedPackage {
        val file = File.createTempFile("backup-symlink-validation-", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            if (line.startsWith(BackupCategory.ROOTFS_PREFIX)) {
                zip.putNextEntry(ZipEntry("files/linux/.installed"))
                zip.write(linuxVersion)
            }
            for (name in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("replacement".toByteArray())
            }
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_SYMLINKS))
            zip.write(line.toByteArray())
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
            zip.write("{\"app\":\"coda\",\"schema\":3}".toByteArray())
        }
        return DataBackup.StagedPackage(file)
    }

    @Test
    fun `rootfs symlink with literal newline target is rejected`() {
        stagedLinks("files/linux/rootfs/bin/tool\t/bin/a\nb").use { packageFile ->
            assertNotNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }

    @Test
    fun `user files absolute symlink target is rejected`() {
        stagedLinks("files/user-link\t/usr/bin/python3").use { packageFile ->
            assertNotNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }

    @Test
    fun `rootfs absolute bin sh symlink remains valid`() {
        stagedLinks("files/linux/rootfs/bin/sh\t/bin/sh").use { packageFile ->
            assertNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }

    private val root get() = File(ctx.filesDir, "linux/rootfs")
    private val original =
        linkedMapOf(
            "bin/second" to "first",
            "bin/first" to "../lib/tool",
            "bin/directory" to "../lib",
            "bin/absolute" to "/bin/sh",
            "bin/alias" to "absolute",
            "etc/resolv.conf" to "/etc/resolv.conf",
        )

    private fun makeLinks(links: Map<String, String>) {
        File(root, "lib/tool").apply { parentFile!!.mkdirs() }.writeText("before")
        for ((path, target) in links) {
            val file = File(root, path).apply { parentFile!!.mkdirs() }
            Files.createSymbolicLink(file.toPath(), File(target).toPath())
        }
    }

    private fun assertLinks(links: Map<String, String>) {
        for ((path, target) in links) {
            val file = File(root, path).toPath()
            assertTrue(path, Files.isSymbolicLink(file))
            assertEquals(path, target, Files.readSymbolicLink(file).toString())
        }
    }

    @Test
    fun `export and restore retain parent segments directory targets and chains without dangling links`() {
        makeLinks(original + mapOf("bin/missing" to "absent", "bin/also-missing" to "missing", "bin/escape" to "../../../user"))
        File(ctx.filesDir, "linux/.installed").writeBytes(linuxVersion)
        File(ctx.filesDir, "user").writeText("outside guest")
        val file = File(ctx.cacheDir, "links.zip")
        DataBackup.export(ctx, Uri.fromFile(file), setOf(BackupCategory.ROOTFS, BackupCategory.USER_FILES))
        ZipFile(file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry(BackupCategory.ENTRY_SYMLINKS)).bufferedReader().use { it.readLines() }
            assertEquals(original.map { (path, target) -> "files/linux/rootfs/$path\t$target" }.toSet(), manifest.toSet())
        }
        original.keys.forEach { Files.delete(File(root, it).toPath()) }
        DataBackup.importLocal(ctx, file)
        assertLinks(original)
    }

    @Test
    fun `relative targets cannot leave a restore root even if they reenter it or the destination exists`() {
        for (line in listOf(
            "files/linux/rootfs/bin/link\t../../../user",
            "files/bin/link\t../../files/user",
            "databases/link\t../files/user",
            "no-backup/link\t../files/user",
        )) {
            stagedLinks(line, "files/user").use { assertNotNull(line, DataBackup.validateStaged(ctx, it)) }
        }
    }

    @Test
    fun `a relative target must come from the package not an existing local file`() {
        File(ctx.filesDir, "user").writeText("not exported")
        stagedLinks("files/bin/link\t../user").use { assertNotNull(DataBackup.validateStaged(ctx, it)) }
        stagedLinks("files/bin/link\t../user", "files/user").use { assertNull(DataBackup.validateStaged(ctx, it)) }
    }

    @Test
    fun `parent segments cannot collapse a link in the incoming manifest`() {
        stagedLinks("files/d/old\tx/../target\nfiles/d/x\ttarget", "files/d/target").use { pkg ->
            assertNotNull(DataBackup.validateStaged(ctx, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
        }
        assertFalse(File(ctx.filesDir, "d/target").exists())
    }

    @Test
    fun `interrupted import removes new link before replaying old parent segments`() {
        val dir = File(ctx.filesDir, "d").apply { mkdirs() }
        val target = File(dir, "target").apply { writeText("before") }
        val old = File(dir, "old").toPath()
        val x = File(dir, "x").toPath()
        Files.createSymbolicLink(old, File("x/../target").toPath())
        val occupied = File(dir, "occupied").apply { mkdirs() }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.USER_FILES)) is BackupRollback.Outcome.Created)

        // The overwritten old link is journaled before x. Both preflight and journal replay
        // must see x as absent, even though it is still a link when recovery starts.
        stagedLinks("files/d/x\ttarget\nfiles/d/occupied\ttarget", "files/d/target", "files/d/old").use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
        }
        assertEquals("replacement", target.readText())
        assertEquals("replacement", old.toFile().readText())
        assertTrue(Files.isSymbolicLink(x))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertEquals("before", target.readText())
        assertEquals("x/../target", Files.readSymbolicLink(old).toString())
        assertFalse(Files.exists(x, NOFOLLOW_LINKS))
        assertTrue(occupied.isDirectory)
    }

    @Test
    fun `interrupted import restores each overwritten readlink and removes only the new link`() {
        val links = original + ("bin/dangling" to "missing")
        makeLinks(links)
        File(root, "occupied/child").apply { parentFile!!.mkdirs() }.writeText("cannot replace directory")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.ROOTFS)) is BackupRollback.Outcome.Created)
        val incoming =
            listOf("bin/second", "bin/directory", "bin/new", "occupied").joinToString("\n") {
                "files/linux/rootfs/$it\t/bin/replacement"
            }
        stagedLinks(incoming, "files/linux/rootfs/bin/first", "files/linux/rootfs/bin/dangling").use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
        }
        assertEquals("replacement", File(root, "bin/first").readText())
        assertEquals("replacement", File(root, "bin/dangling").readText())
        assertLinks(mapOf("bin/second" to "/bin/replacement", "bin/new" to "/bin/replacement"))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertFalse(Files.exists(File(root, "bin/new").toPath(), NOFOLLOW_LINKS))
        // 本地回滚点可能来自尚未装配完整的环境，仍须能回放并撤销导入的 marker。
        assertFalse(File(ctx.filesDir, "linux/.installed").exists())
        assertLinks(links)
        assertEquals("before", File(root, "lib/tool").readText())
    }
}
