package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 左滑进工作区的手势判定。
 *
 * 这些用例锁定三件事：拖拽一旦开始就只属于工作区、抬手用最终位移算比例、
 * 非会话页不能进工作区。
 */
class WorkspaceGesturePolicyTest {
    private val screen = 1000

    @Test
    fun `edge starts are narrow and reject vertical or outward movement after slop`() {
        val left = requireNotNull(WorkspaceGesturePolicy.startEdge(8f, screen, 24))
        val right = requireNotNull(WorkspaceGesturePolicy.startEdge(980f, screen, 24))
        assertNull(WorkspaceGesturePolicy.startEdge(25f, screen, 24))
        assertNull(WorkspaceGesturePolicy.startEdge(974f, screen, 24))
        assertNull(WorkspaceGesturePolicy.startEdge(0f, 0, 24))
        assertFalse(WorkspaceGesturePolicy.rejected(left, 0f, 2f, 8))
        assertFalse(WorkspaceGesturePolicy.rejected(right, -40f, 8f, 8))
        assertTrue(WorkspaceGesturePolicy.rejected(left, 10f, -20f, 8))
        assertTrue(WorkspaceGesturePolicy.rejected(left, -12f, 2f, 8))
        assertTrue(WorkspaceGesturePolicy.rejected(right, 12f, 2f, 8))
    }

    @Test
    fun `vertical jitter neither extends a reverse fling nor hides the next one`() {
        fun release(
            frames: Int,
            heldX: Float = 106f,
            upX: Float = heldX,
        ): WorkspaceBackDrag.Result {
            val drag = WorkspaceBackDrag(pointer = 0, x = 1f, y = 150f, slop = 8, distance = 72, minVelocity = 50, maxVelocity = 8000)
            drag.update(110f, 150f, 1000L, up = false)
            drag.update(heldX, 150f, 1016L, up = false)
            repeat(frames) { i ->
                drag.update(heldX, if (i % 2 == 0) 151f else 149f, 1032L + i * 16L, up = false)
            }
            return drag.update(upX, 150f, 1032L + frames * 16L, up = true)
        }

        // 横向只回撤 4px，不足 slop。纯纵向 MOVE 不续期，96ms 时反向速度有效，112ms 时已失效。
        assertEquals(WorkspaceBackDrag.Result.Cancel, release(frames = 5))
        assertEquals(WorkspaceBackDrag.Result.Commit, release(frames = 6))
        // 新的反甩仍按最后一帧计速；超过 slop 的回撤不随速度过期。
        assertEquals(WorkspaceBackDrag.Result.Cancel, release(frames = 6, upX = 103f))
        assertEquals(WorkspaceBackDrag.Result.Cancel, release(frames = 6, heldX = 100f))
    }

    private fun ctx(
        outsideSessionPage: Boolean = false,
        fullDrawerVisible: Boolean = false,
        drawerOpen: Boolean = false,
        dragActive: Boolean = false,
    ) = WorkspaceGesturePolicy.Context(
        outsideSessionPage = outsideSessionPage,
        fullDrawerVisible = fullDrawerVisible,
        drawerOpen = drawerOpen,
        workspaceDragActive = dragActive,
        dragStartPx = 60,
        edgePx = 48,
        screenWidth = screen,
    )

    @Test
    fun `drag stays locked to workspace when finger reverses`() {
        val action = WorkspaceGesturePolicy.decideMove(200f, 10f, ctx(dragActive = true))
        assertEquals(WorkspaceGestureAction.CancelWorkspace, action)
    }

    @Test
    fun `drag keeps previewing while finger moves left`() {
        val action = WorkspaceGesturePolicy.decideMove(-400f, 20f, ctx(dragActive = true))
        assertEquals(WorkspaceGestureAction.DragWorkspace, action)
    }

    @Test
    fun `release past commit fraction opens workspace`() {
        val action = WorkspaceGesturePolicy.decideUp(-400f, 20f, ctx(dragActive = true))
        assertEquals(WorkspaceGestureAction.CommitWorkspace, action)
    }

    @Test
    fun `release below commit fraction bounces back`() {
        val action = WorkspaceGesturePolicy.decideUp(-200f, 20f, ctx(dragActive = true))
        assertEquals(WorkspaceGestureAction.CancelWorkspace, action)
    }

    @Test
    fun `release after reversing does not open workspace`() {
        val action = WorkspaceGesturePolicy.decideUp(120f, 20f, ctx(dragActive = true))
        assertEquals(WorkspaceGestureAction.CancelWorkspace, action)
    }

    @Test
    fun `settings page only opens the drawer`() {
        assertEquals(
            WorkspaceGestureAction.OpenDrawer,
            WorkspaceGesturePolicy.decideMove(200f, 10f, ctx(outsideSessionPage = true)),
        )
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-400f, 10f, ctx(outsideSessionPage = true)),
        )
    }

    @Test
    fun `search page is treated as outside the session page`() {
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(
                -400f,
                10f,
                WorkspaceGesturePolicy.Context(
                    outsideSessionPage = true,
                    fullDrawerVisible = false,
                    drawerOpen = false,
                    workspaceDragActive = false,
                    dragStartPx = 60,
                    edgePx = 48,
                    screenWidth = screen,
                ),
            ),
        )
        assertEquals(
            WorkspaceGestureAction.CancelWorkspace,
            WorkspaceGesturePolicy.decideUp(-400f, 10f, ctx(outsideSessionPage = true)),
        )
    }

    @Test
    fun `full drawer closes on left swipe`() {
        assertEquals(
            WorkspaceGestureAction.HideFullDrawer,
            WorkspaceGesturePolicy.decideMove(-200f, 10f, ctx(fullDrawerVisible = true)),
        )
    }

    @Test
    fun `open drawer widens to full drawer on right swipe`() {
        assertEquals(
            WorkspaceGestureAction.ShowFullDrawer,
            WorkspaceGesturePolicy.decideMove(200f, 10f, ctx(drawerOpen = true)),
        )
        assertEquals(
            WorkspaceGestureAction.OpenDrawer,
            WorkspaceGesturePolicy.decideMove(200f, 10f, ctx()),
        )
    }

    @Test
    fun `open drawer closes on left swipe instead of opening workspace`() {
        assertEquals(
            WorkspaceGestureAction.CloseDrawer,
            WorkspaceGesturePolicy.decideMove(-400f, 10f, ctx(drawerOpen = true)),
        )
        assertEquals(
            WorkspaceGestureAction.CloseDrawer,
            WorkspaceGesturePolicy.decideUp(-400f, 10f, ctx(drawerOpen = true)),
        )
    }

    @Test
    fun `preview starts only after the drag threshold`() {
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-59f, 10f, ctx()),
        )
        assertEquals(
            WorkspaceGestureAction.DragWorkspace,
            WorkspaceGesturePolicy.decideMove(-61f, 10f, ctx()),
        )
    }

    @Test
    fun `vertical movement never starts a drag`() {
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-61f, 200f, ctx()),
        )
    }

    @Test
    fun `upward movement never starts a drag`() {
        // OCR #994：dy < 0 时旧守卫 `-dx > dy` 恒真，上滑漂移会误开预览。
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-61f, -200f, ctx()),
        )
    }

    @Test
    fun `upward drift never opens the drawer`() {
        // dx 过了边缘阈值，但 dy 才是主轴：非会话页不得开抽屉。
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(200f, -400f, ctx(outsideSessionPage = true)),
        )
        assertEquals(
            WorkspaceGestureAction.CancelWorkspace,
            WorkspaceGesturePolicy.decideUp(200f, -400f, ctx(outsideSessionPage = true)),
        )
    }

    @Test
    fun `upward drift never closes an open drawer`() {
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-400f, -500f, ctx(drawerOpen = true)),
        )
        assertEquals(
            WorkspaceGestureAction.CancelWorkspace,
            WorkspaceGesturePolicy.decideUp(-400f, -500f, ctx(drawerOpen = true)),
        )
    }

    @Test
    fun `upward drift never hides the full drawer`() {
        assertEquals(
            WorkspaceGestureAction.None,
            WorkspaceGesturePolicy.decideMove(-400f, -500f, ctx(fullDrawerVisible = true)),
        )
    }

    @Test
    fun `upward flick does not commit the workspace`() {
        // 旧代码 decideUp 的兜底 leftSwipe 会命中，0.4 >= 0.28 → CommitWorkspace。
        assertEquals(
            WorkspaceGestureAction.CancelWorkspace,
            WorkspaceGesturePolicy.decideUp(-400f, -600f, ctx()),
        )
    }

    @Test
    fun `commit threshold is reported once when crossed`() {
        // 左滑是负位移：200px 对应 20%，还没到 28%；400px 对应 40%，已经跨过。
        val fractionUnder = WorkspaceGesturePolicy.fractionOf(-200f, screen)
        val fractionOver = WorkspaceGesturePolicy.fractionOf(-400f, screen)
        assertFalse(WorkspaceGesturePolicy.crossedCommit(fractionUnder, fractionUnder))
        assertTrue(WorkspaceGesturePolicy.crossedCommit(fractionUnder, fractionOver))
        assertFalse(WorkspaceGesturePolicy.crossedCommit(fractionOver, 0.5f))
        assertTrue(WorkspaceGesturePolicy.crossedCommit(0f, WorkspaceGesturePolicy.COMMIT_FRACTION))
    }

    @Test
    fun `fraction is clamped and never negative`() {
        assertEquals(0f, WorkspaceGesturePolicy.fractionOf(300f, screen), 0.0001f)
        assertEquals(1f, WorkspaceGesturePolicy.fractionOf(-4000f, screen), 0.0001f)
        assertEquals(0.4f, WorkspaceGesturePolicy.fractionOf(-400f, screen), 0.0001f)
        assertEquals(0f, WorkspaceGesturePolicy.fractionOf(-400f, 0), 0.0001f)
    }
}
