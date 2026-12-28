package com.coda.mobileui.workspace

import com.coda.mobileui.core.ArchiveDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class WorkspaceZipTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun zipOf(vararg entries: Pair<String, String>): File {
        val pack = temp.newFile("sample.zip")
        ZipOutputStream(pack.outputStream()).use { zip ->
            for ((name, body) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
        return pack
    }

    @Test
    fun `skip traversal and sibling prefix without losing valid nested entries`() {
        val root = File(temp.root, "out")
        val sibling = temp.newFolder("out-other")
        val pack =
            zipOf(
                "../escape" to "bad",
                "a/../../out-other/dir/" to "",
                "../out-other/file" to "bad",
                "a/../rebound" to "bad",
                "." to "bad",
                File(sibling, "absolute").absolutePath to "bad",
                "./empty/" to "",
                "./nested/./file.txt" to "内容",
            )

        assertTrue(WorkspaceZip.extract(pack, root))
        assertFalse(File(temp.root, "escape").exists())
        assertTrue(sibling.listFiles()!!.isEmpty())
        assertEquals(setOf("empty", "nested"), root.list()!!.toSet())
        assertTrue(File(root, "empty").isDirectory)
        assertEquals("内容", File(root, "nested/file.txt").readText())
    }

    @Test
    fun `links inside the extraction directory are never followed`() {
        val root = temp.newFolder("out").canonicalFile
        val sibling = temp.newFolder("out-other")
        val outside = File(sibling, "existing").apply { writeText("old") }
        val missing = File(sibling, "missing")
        Files.createSymbolicLink(File(root, "alias").toPath(), sibling.toPath())
        Files.createSymbolicLink(File(root, "leaf").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), missing.toPath())
        val pack =
            zipOf(
                "alias/sub/" to "",
                "alias/sub/file" to "bad",
                "leaf" to "bad",
                "dangling" to "bad",
                "good" to "ok",
            )

        ArchiveDirectory.open(root.toPath()) { stage ->
            ZipFile(pack).use { assertTrue(WorkspaceZip.extractEntries(it, stage, 1024)) }
        }
        assertEquals("ok", File(root, "good").readText())
        assertEquals("old", outside.readText())
        assertFalse(File(sibling, "sub").exists())
        assertFalse(missing.exists())
        for (name in listOf("alias", "leaf", "dangling")) {
            assertTrue(Files.isSymbolicLink(File(root, name).toPath()))
        }
    }

    @Test
    fun `an existing directory or link is not ours to extract into or clean up`() {
        val existing = temp.newFolder("existing")
        val keep = File(existing, "keep").apply { writeText("old") }
        val link = File(temp.root, "link")
        Files.createSymbolicLink(link.toPath(), existing.toPath())
        val pack = zipOf("keep" to "new")

        assertFalse(WorkspaceZip.extract(pack, existing))
        assertFalse(WorkspaceZip.extract(pack, link))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("old", keep.readText())
    }

    @Test
    fun `cumulative overflow removes the whole tree and exact limit allows retry`() {
        val root = File(temp.root, "out")
        val body = "x".repeat(DEFAULT_BUFFER_SIZE + 1)
        val pack = zipOf("first" to "a", "nested/second" to body)

        assertFalse(WorkspaceZip.extract(pack, root, maxBytes = body.length.toLong()))
        assertEquals(setOf(pack.name), temp.root.list()!!.toSet())
        assertTrue(WorkspaceZip.extract(pack, root, maxBytes = body.length + 1L))
        assertEquals("a", File(root, "first").readText())
        assertEquals(body, File(root, "nested/second").readText())
    }

    @Test
    fun `a write failure also removes partial output`() {
        val root = File(temp.root, "out")
        val pack = zipOf("file" to "first", "file/child" to "second")
        assertFalse(WorkspaceZip.extract(pack, root))
        assertEquals(setOf(pack.name), temp.root.list()!!.toSet())
    }

    @Test
    fun `failure opening the stage allows retry`() = assertOpenFailureAllowsRetry(reservation = false)

    @Test
    fun `failure opening the reservation allows retry`() = assertOpenFailureAllowsRetry(reservation = true)

    private fun assertOpenFailureAllowsRetry(reservation: Boolean) {
        val root = File(temp.root, "out")
        val pack = zipOf("file" to "ok")
        var failedOpen = false
        val beforeOpen: (Path) -> Unit = { path ->
            val isReservation = path.fileName.toString() == root.name
            if (isReservation == reservation) {
                failedOpen = true
                throw IOException("Too many open files")
            }
        }

        val ok =
            WorkspaceZip.extractToNewDirectory(root, beforeOpen) { stage ->
                stage.writeAtomically(stage.path.resolve("file")) { it.write(1) }
                true
            }
        assertTrue(failedOpen)
        assertFalse(ok)
        assertEquals(setOf(pack.name), temp.root.list()!!.toSet())
        assertTrue(WorkspaceZip.extract(pack, root))
        assertEquals("ok", File(root, "file").readText())
    }

    @Test
    fun `opening a replaced reservation never removes the empty replacement`() {
        val root = File(temp.root, "out")
        val saved = File(temp.root, "saved")
        val beforeOpen: (Path) -> Unit = { path ->
            if (path.fileName.toString() == root.name) {
                Files.move(path, saved.toPath())
                Files.createDirectory(path)
            }
        }
        assertFalse(WorkspaceZip.extractToNewDirectory(root, beforeOpen) { true })
        assertEquals(setOf("out", "saved"), temp.root.list()!!.toSet())
        assertTrue(root.isDirectory)
    }

    @Test
    fun `failed extraction never cleans up a replacement staging tree`() {
        val root = File(temp.root, "out")
        val replacement = temp.newFolder("replacement")
        File(replacement, "keep").writeText("old")
        val moved = File(temp.root, "moved")
        val ok =
            WorkspaceZip.extractToNewDirectory(root) { stage ->
                Files.move(stage.path, moved.toPath())
                Files.move(replacement.toPath(), stage.path)
                true
            }
        assertFalse(ok)
        assertFalse(root.exists())
        val stage = temp.root.listFiles()!!.single { it.name.startsWith(".coda-zip-") }
        assertEquals("old", File(stage, "keep").readText())
    }

    @Test
    fun `rollback does not enter a replaced real subdirectory`() {
        val root = File(temp.root, "out")
        val replacement = temp.newFolder("replacement")
        File(replacement, "keep").writeText("old")
        val ok =
            WorkspaceZip.extractToNewDirectory(root) { stage ->
                val sub = stage.path.resolve("sub")
                stage.ensureDirectory(sub)
                Files.move(sub, temp.root.toPath().resolve("saved"))
                Files.move(replacement.toPath(), sub)
                false
            }
        assertFalse(ok)
        assertFalse(root.exists())
        val stage = temp.root.listFiles()!!.single { it.name.startsWith(".coda-zip-") }
        assertEquals("old", File(stage, "sub/keep").readText())
    }

    @Test
    fun `a target created during extraction wins and staging is discarded`() {
        val root = File(temp.root, "out")
        val ok =
            WorkspaceZip.extractToNewDirectory(root) { stage ->
                stage.ensureDirectory(stage.path.resolve("nested"))
                assertTrue(root.mkdir())
                File(root, "keep").writeText("old")
                true
            }
        assertFalse(ok)
        assertEquals(setOf("out"), temp.root.list()!!.toSet())
        assertEquals("old", File(root, "keep").readText())
    }

    @Test
    fun `swapped directory cannot redirect writes or cleanup through a link`() {
        val root = File(temp.root, "out")
        val outside = temp.newFolder("outside")
        val keep = File(outside, "keep").apply { writeText("old") }
        val ok =
            WorkspaceZip.extractToNewDirectory(root) { stage ->
                val sub = stage.path.resolve("sub")
                stage.ensureDirectory(sub)
                stage.writeAtomically(sub.resolve("keep")) { output ->
                    Files.move(sub, stage.path.resolve("moved"))
                    Files.createSymbolicLink(sub, outside.toPath())
                    output.write(1)
                }
                true
            }
        assertFalse(ok)
        assertEquals(setOf("outside"), temp.root.list()!!.toSet())
        assertEquals("old", keep.readText())
    }
}
