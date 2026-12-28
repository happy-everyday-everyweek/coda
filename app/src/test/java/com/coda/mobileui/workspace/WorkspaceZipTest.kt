package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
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

        ZipFile(pack).use { assertTrue(WorkspaceZip.extractEntries(it, root.toPath(), 1024)) }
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
        assertFalse(root.exists())
        assertTrue(WorkspaceZip.extract(pack, root, maxBytes = body.length + 1L))
        assertEquals("a", File(root, "first").readText())
        assertEquals(body, File(root, "nested/second").readText())
    }

    @Test
    fun `a write failure also removes partial output`() {
        val root = File(temp.root, "out")
        val pack = zipOf("file" to "first", "file/child" to "second")
        assertFalse(WorkspaceZip.extract(pack, root))
        assertFalse(root.exists())
    }
}
