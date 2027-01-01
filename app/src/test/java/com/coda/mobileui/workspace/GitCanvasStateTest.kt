package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitCanvasStateTest {
    private fun commit(
        id: String,
        vararg parents: String,
    ) = Git.Commit(id, parents.toList(), "Alex", 0, "", "subject $id")

    private val canvas =
        GitCanvasState().apply {
            commits = (0..99).map { commit("$it", "${it + 1}") }
            onSizeChanged(360, 500)
            onPick = { selected = it.hash }
        }

    @Test
    fun verticalPanDoesNotDriftHorizontallyAndHitTestFollowsTransform() {
        canvas.onTransform(120f, 160f, 14f, -canvas.rowHeight * 10f, 1f)
        assertEquals(0f, canvas.offsetX, 0.001f)
        assertEquals("10", canvas.hit(120f, 36f)?.hash)
        canvas.onTransform(120f, 160f, 0f, 0f, 1.8f)
        assertTrue(canvas.transformed)
        canvas.onTap(120f, 160f)
        assertEquals("12", canvas.selected)
        canvas.fitTo(canvas.selected)
        assertFalse(canvas.transformed)
        assertEquals("12", canvas.hit(120f, 250f)?.hash)
    }

    @Test
    fun panelExpansionKeepsSelectedCommitVisibleWithoutResettingZoom() {
        canvas.onTransform(120f, 160f, 0f, 0f, 1.5f)
        canvas.onTap(120f, 480f)
        val row = canvas.rowOf.getValue(checkNotNull(canvas.selected))
        canvas.onSizeChanged(360, 260)
        val bottom = canvas.offsetY + (row + 1) * canvas.rowHeight * canvas.scale
        assertTrue(bottom in 1f..260f)
        assertEquals(1.5f, canvas.scale, 0.001f)
    }

    @Test
    fun laneColorFollowsTopologyAndNotHash() {
        canvas.commits = listOf(commit("merge", "a", "b"), commit("b", "root"), commit("a", "root"), commit("root"))
        assertEquals(canvas.colorIndex(0), canvas.colorIndex(2))
        assertNotEquals(canvas.colorIndex(0), canvas.colorIndex(1))
        assertEquals(8, canvas.edgeCount())
        assertNull(canvas.hit(120f, 360f))
    }

    @Test
    fun accessibleSelectionSkipsNonTargetsAndReportsPickedCommit() {
        canvas.dimOthers = true
        canvas.candidates = setOf("4", "91")
        assertTrue(canvas.step(1))
        assertEquals("4", canvas.selected)
        assertTrue(canvas.step(1))
        assertTrue(canvas.summary().contains("subject 91"))
        assertEquals("91", canvas.hit(120f, 250f)?.hash)
        assertFalse(canvas.step(1))
        assertTrue(canvas.step(-1))
        assertEquals("4", canvas.selected)
    }

    @Test
    fun changeBadgeKeepsBothColumnsAndOriginalFilename() {
        assertEquals(GitEntry("name with spaces", badge = " M"), gitChangeEntry(" M name with spaces"))
        assertEquals(GitEntry("old -> new", badge = "R "), gitChangeEntry("R  old -> new"))
        assertEquals(GitEntry("new", badge = "??"), gitChangeEntry("?? new"))
        assertTrue(gitChangeEntry("UU conflicted").error)
        assertEquals(GitEntry("fatal: no repo"), gitChangeEntry("fatal: no repo"))
    }

    @Test
    fun scrollingSkipsFinishedEdgesButKeepsLongMergeEdges() {
        assertEquals(158, canvas.firstEdgeAt(80))
        canvas.commits = listOf(commit("m", "a", "c"), commit("a", "b"), commit("b", "c"), commit("c"))
        assertEquals(2, canvas.firstEdgeAt(2))
        assertEquals(3, canvas.edgeAt(canvas.firstEdgeAt(2) + 1))
    }
}
