package com.coda.mobileui.workspace

import kotlin.math.abs

/** 一次手势应该执行的动作。 */
internal enum class WorkspaceGestureAction {
    /** 不做任何事，手势继续交给子 View。 */
    None,

    /** 打开半屏抽屉。 */
    OpenDrawer,

    /** 半屏抽屉加宽成整屏。 */
    ShowFullDrawer,

    /** 整屏抽屉收回半屏。 */
    HideFullDrawer,

    /** 半屏抽屉收起。 */
    CloseDrawer,

    /** 更新跟手预览宽度。 */
    DragWorkspace,

    /** 松手进入工作区。 */
    CommitWorkspace,

    /** 回弹并清理预览，不进入任何页面。 */
    CancelWorkspace,
}

/**
 * 主界面边缘手势的判定。
 *
 * 判定与观察分离：这里只吃位移和当前状态，输出动作，所以不需要真机就能验证。
 * 三条硬规则：拖拽一旦开始就锁定给工作区；抬手按最终位移算比例；
 * 设置页、搜索结果页这类非会话页永远不进入工作区。
 */
internal object WorkspaceGesturePolicy {
    /** 只有从窗口物理边缘向内起划才参与竞争。位移阈值不是命中区。 */
    const val START_ZONE_DP = 24

    enum class Edge { Left, Right }

    fun startEdge(
        x: Float,
        width: Int,
        zone: Int,
    ): Edge? =
        when {
            width <= 2 * zone || x < 0f || x >= width -> null
            x < zone -> Edge.Left
            x >= width - zone -> Edge.Right
            else -> null
        }

    /** 首次明确的纵向或反向移动永久让出手势，不能在 UP 时重新认领。 */
    fun rejected(
        edge: Edge,
        dx: Float,
        dy: Float,
        slop: Int,
    ): Boolean = (abs(dy) > slop && abs(dy) >= abs(dx)) || (if (edge == Edge.Left) dx < -slop else dx > slop)

    /** 抽屉开合与工作区提交共用的边缘阈值（dp）。 */
    const val EDGE_DP = 48

    /** 跟手预览出现的阈值（dp）。 */
    const val DRAG_START_DP = 60

    /** 拖出这个比例，松手就进工作区；不到就回弹。 */
    const val COMMIT_FRACTION = 0.28f

    /** 判定所需的当前状态。 */
    data class Context(
        /** 设置页、Bot 页、搜索结果页：只允许打开抽屉。 */
        val outsideSessionPage: Boolean,
        val fullDrawerVisible: Boolean,
        val drawerOpen: Boolean,
        /** 本次手势已经在拖工作区预览。 */
        val workspaceDragActive: Boolean,
        val dragStartPx: Int,
        val edgePx: Int,
        val screenWidth: Int,
    )

    fun decideMove(
        dx: Float,
        dy: Float,
        context: Context,
    ): WorkspaceGestureAction {
        // 已经开始拖工作区：本次手势就归工作区，反向只回弹，不许再命中抽屉分支。
        // CancelWorkspace 只是「收起预览」的信号，不是解锁（OCR #821）：
        // 调用方不得据此复位 workspaceDragActive（MainActivity 已按此实现），
        // 锁只在 DOWN/UP/CANCEL 释放，否则同一手势反向右滑会再开抽屉。
        if (context.workspaceDragActive) {
            return if (dx >= 0f) WorkspaceGestureAction.CancelWorkspace else WorkspaceGestureAction.DragWorkspace
        }
        if (context.outsideSessionPage) {
            // 与 decideUp 同一把 drawerOpen 守卫（OCR medium）：抽屉已开就不再发
            // OpenDrawer，否则 MOVE 阶段每次判定都重复走开抽屉路径。
            return if (rightSwipe(dx, dy, context) && !context.drawerOpen) {
                WorkspaceGestureAction.OpenDrawer
            } else {
                WorkspaceGestureAction.None
            }
        }
        if (context.fullDrawerVisible) {
            return if (leftSwipe(dx, dy, context)) WorkspaceGestureAction.HideFullDrawer else WorkspaceGestureAction.None
        }
        val drawerAction = swipeAction(dx, dy, context)
        if (drawerAction != null) return drawerAction
        return if (dx <= -context.dragStartPx.toFloat() && abs(dx) > abs(dy) && !context.drawerOpen) {
            WorkspaceGestureAction.DragWorkspace
        } else {
            WorkspaceGestureAction.None
        }
    }

    fun decideUp(
        dx: Float,
        dy: Float,
        context: Context,
    ): WorkspaceGestureAction {
        // 拖拽过就只看工作区：比例按抬手这一刻的位移现算，不读 MOVE 阶段缓存的旧值。
        // 没拖过但抬手位移够大也算：快速一划时 MOVE 采样可能不足，预览还没来得及出现。
        val workspaceSwipe =
            context.workspaceDragActive ||
                (
                    !context.outsideSessionPage &&
                        !context.fullDrawerVisible &&
                        !context.drawerOpen &&
                        leftSwipe(dx, dy, context)
                )
        if (workspaceSwipe) {
            val fraction = fractionOf(dx, context.screenWidth)
            return if (fraction >= COMMIT_FRACTION) {
                WorkspaceGestureAction.CommitWorkspace
            } else {
                WorkspaceGestureAction.CancelWorkspace
            }
        }
        if (context.outsideSessionPage) {
            return if (rightSwipe(dx, dy, context) && !context.drawerOpen) {
                WorkspaceGestureAction.OpenDrawer
            } else {
                WorkspaceGestureAction.CancelWorkspace
            }
        }
        if (context.fullDrawerVisible) {
            return if (leftSwipe(dx, dy, context)) {
                WorkspaceGestureAction.HideFullDrawer
            } else {
                WorkspaceGestureAction.CancelWorkspace
            }
        }
        // 与 decideMove 共用同一段抽屉分支（OCR medium）：阈值或状态变化只改一处。
        return swipeAction(dx, dy, context) ?: WorkspaceGestureAction.CancelWorkspace
    }

    /** 左滑位移换算成展开比例，越界一律夹到 0..1。 */
    fun fractionOf(
        dx: Float,
        screenWidth: Int,
    ): Float {
        if (screenWidth <= 0) return 0f
        return (-dx / screenWidth).coerceIn(0f, 1f)
    }

    /**
     * 这一次位移是否刚好跨过提交阈值。
     *
     * 跨过时给一次触觉反馈，用户在松手前就知道「现在放手会进去」，
     * 不必靠猜 60dp 与 28% 之间的死区。
     */
    fun crossedCommit(
        previousFraction: Float,
        newFraction: Float,
    ): Boolean = previousFraction < COMMIT_FRACTION && newFraction >= COMMIT_FRACTION

    /**
     * 抽屉方向的分支判定，decideMove 与 decideUp 共用（OCR medium）：
     * 右滑把抽屉开出来/加宽，抽屉已开时左滑收起；都不命中返回 null，
     * 由调用方决定后续（MOVE 进拖拽预览，UP 回弹）。
     */
    private fun swipeAction(
        dx: Float,
        dy: Float,
        context: Context,
    ): WorkspaceGestureAction? =
        when {
            rightSwipe(dx, dy, context) -> {
                if (context.drawerOpen) WorkspaceGestureAction.ShowFullDrawer else WorkspaceGestureAction.OpenDrawer
            }

            leftSwipe(dx, dy, context) && context.drawerOpen -> {
                WorkspaceGestureAction.CloseDrawer
            }

            else -> {
                null
            }
        }

    private fun rightSwipe(
        dx: Float,
        dy: Float,
        context: Context,
    ): Boolean = dx > context.edgePx.toFloat() && abs(dx) > abs(dy)

    private fun leftSwipe(
        dx: Float,
        dy: Float,
        context: Context,
    ): Boolean = dx < -context.edgePx.toFloat() && abs(dx) > abs(dy)
}

/** 左缘返回是可撤销的候选；MOVE 只接管触摸，不授权导航。 */
internal class WorkspaceBackDrag(
    val pointer: Int,
    private val x: Float,
    private val y: Float,
    private val slop: Int,
    private val distance: Int,
    private val minVelocity: Int,
    private val maxVelocity: Int,
) {
    private var peak = x
    private var previous = x
    private var previousTime = 0L
    private var lastHorizontalTime = 0L
    private var velocity = 0f

    enum class Result { Pass, Cancel, Take, Commit }

    fun update(
        nowX: Float,
        nowY: Float,
        time: Long,
        up: Boolean,
    ): Result {
        val dx = nowX - x
        val dy = nowY - y
        if (WorkspaceGesturePolicy.rejected(WorkspaceGesturePolicy.Edge.Left, dx, dy, slop)) return Result.Cancel
        // 最后一次 MOVE → UP 也可能反向；不能沿用只统计到 MOVE 的整段平均速度。
        // 纯纵向抖动仍是下次测速的起点，但不能给上一次横向速度续期。
        if (previous != nowX) {
            val speed = 1000f * (nowX - previous) / (time - previousTime).coerceAtLeast(1L)
            velocity = speed.coerceIn(-maxVelocity.toFloat(), maxVelocity.toFloat())
            lastHorizontalTime = time
        } else if (time - lastHorizontalTime > 100L) {
            velocity = 0f
        }
        previous = nowX
        previousTime = time
        peak = maxOf(peak, nowX)
        if (dx <= distance || dx <= abs(dy) * 2) return Result.Pass
        if (!up) return Result.Take
        return if (peak - nowX > slop || velocity <= -minVelocity) Result.Cancel else Result.Commit
    }
}
