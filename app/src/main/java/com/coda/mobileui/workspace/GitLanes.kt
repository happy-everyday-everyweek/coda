package com.coda.mobileui.workspace

import java.util.TreeSet

/**
 * 提交图的泳道分配（纯算法，不依赖 View）。
 *
 * 从 GitCanvasView.rebuildLanes 里抽出来，是为了能单测合并提交与重复父提交这类
 * 容易让泳道泄漏的形状——原先它内联在 View 里，只能靠肉眼看画布判断（#527）。
 */
object GitLanes {
    /** 分配结果：每行的泳道号，以及实际用到的泳道数。 */
    data class Layout(val laneOf: IntArray, val laneCount: Int, val rowOf: Map<String, Int>) {
        override fun equals(other: Any?): Boolean =
            other is Layout && laneOf.contentEquals(other.laneOf) && laneCount == other.laneCount && rowOf == other.rowOf

        override fun hashCode(): Int = 31 * (31 * laneOf.contentHashCode() + laneCount) + rowOf.hashCode()
    }

    /**
     * 输入是「每行的 hash 与父 hash 列表」，顺序即绘制顺序（新→旧）。
     *
     * 释放条件是本轮修复的核心：只有当父提交的行号严格大于当前行号时，
     * 该泳道才需要继续占用。用 containsKey 判断会让已绘制过的父提交也命中，
     * 合并提交与重复父因此永不释放，laneCount 只增不减（#527）。
     */
    fun assign(rows: List<Pair<String, List<String>>>): Layout {
        val rowOf = HashMap<String, Int>(rows.size)
        for ((index, row) in rows.withIndex()) rowOf[row.first] = index
        // 泳道查找改用哈希表 + 有序空闲集 + 释放登记（OCR r1）：原实现每行都要
        // indexOfFirst/none 线性扫 active，行尾还全量扫描释放，长历史 × 多并发
        // 泳道时是 O(rows × lanes)。现在：
        // - laneOf：占用中的父提交 hash → 泳道，占用查询 O(1)；
        // - freeLanes：空闲泳道号有序集，pollFirst 取最小号，与原「最左空槽」同序；
        // - pendingByRow：写入父提交时登记预计释放行，行号到达按桶取出，替代
        //   行尾全量扫描；登记项行尾以 laneOf 是否仍在位校验，槽位被改写后
        //   的旧登记自动失效。
        val laneOf = HashMap<String, Int>(rows.size)
        val freeLanes = TreeSet<Int>()
        val pendingByRow = HashMap<Int, MutableList<Pair<String, Int>>>()
        var allocated = 0
        val result = IntArray(rows.size)

        // 行尾释放登记：目标行已过（或父提交不在本次列表里）就当行释放，
        // 否则登记到目标行，行号到达时统一交还泳道。
        fun scheduleRelease(
            parent: String,
            slot: Int,
            writtenAt: Int,
        ) {
            val target = rowOf[parent]
            val releaseAt = if (target == null || target <= writtenAt) writtenAt else target
            pendingByRow.getOrPut(releaseAt) { mutableListOf() }.add(parent to slot)
        }

        for ((index, row) in rows.withIndex()) {
            val hash = row.first
            val parents = row.second
            // 泳道沿用即槽位交接：先摘掉占用登记，槽位随后按首父改写或空出。
            var lane = laneOf.remove(hash) ?: -1
            val tookOver = lane >= 0
            if (!tookOver) {
                lane = if (freeLanes.isNotEmpty()) freeLanes.pollFirst() else allocated++
            }
            result[index] = lane
            // 首父若已被别的泳道占用（上游合并把它当作第二父），再写入会造成同一提交
            // 占两条泳道，多出的槽位直到该提交那一行才释放（#527 同类泄漏）；
            // 此时应释放当前泳道，父提交仍由原泳道继续追踪。
            // 沿用的泳道在判定时仍算持有当前 hash，与原 indexOfFirst 同口径。
            val firstParent = parents.firstOrNull()
            if (firstParent == null || laneOf.containsKey(firstParent) || (firstParent == hash && tookOver)) {
                freeLanes.add(lane)
            } else {
                laneOf[firstParent] = lane
                scheduleRelease(firstParent, lane, index)
            }
            for (parent in parents.drop(1)) {
                if (!laneOf.containsKey(parent)) {
                    val free = if (freeLanes.isNotEmpty()) freeLanes.pollFirst() else allocated++
                    laneOf[parent] = free
                    scheduleRelease(parent, free, index)
                }
            }
            // 行尾释放：目标行已到的父提交交还泳道。
            pendingByRow.remove(index)?.forEach { (expected, slot) ->
                if (laneOf[expected] == slot) {
                    laneOf.remove(expected)
                    freeLanes.add(slot)
                }
            }
        }
        return Layout(result, ((result.maxOrNull() ?: 0) + 1).coerceAtLeast(1), rowOf)
    }
}
