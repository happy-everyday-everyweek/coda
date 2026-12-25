package com.coda.mobileui

/**
 * 活跃度热力图的纯数据模型与纯函数（#1136 从旧 View 版 UsageHeatmapView 抽出，
 * 与迁移前保持同名同口径，供 Compose 版组件和 JVM 单测使用）。
 */
object UsageHeatmapView {
    /** 一格的数据。null 表示这一格不属于统计区间（周首尾补齐用）。 */
    internal data class Cell(
        val level: Int,
        val tokens: Long,
        val turns: Int,
        val date: String,
    )
}

/**
 * 生成热图的一格；不在 [first]..[last] 区间内的日期返回 null。
 *
 * 首周从周日开始、末周补齐到周六，这两段里有日期根本不在统计范围内。之前给它们
 * 发的是 level=0 的真实格子：颜色与「无活动」相同，点上去还说「无活动」——
 * 把「没有数据」说成了「统计过但没使用」。ISO 日期字符串可以直接比大小。
 */
internal fun heatCellFor(
    key: String,
    first: String,
    last: String,
    tokens: Long,
    turns: Int = 0,
    levelOf: (Long) -> Int,
): UsageHeatmapView.Cell? =
    if (key < first || key > last) {
        null
    } else {
        UsageHeatmapView.Cell(levelOf(tokens), tokens, turns, key)
    }

/**
 * 分位定级器；正样本不同值少于 4 个，或分位阈值塌缩、最高档为空时，
 * 三分位会退化（t1==t2==t3 或 t3 等于最大值），唯一/并列的最大值只能拿到较浅档。
 * 退化时按值排名分档，保证最大值能到 4 档。
 */
internal fun quantileLeveler(
    positive: List<Long>,
    t1: Long,
    t2: Long,
    t3: Long,
): (Long) -> Int {
    // 自行排序（OCR low #827）：排名映射只有在升序时才与「值越大档越高」一致，
    // 不能依赖调用方一定传排好序的列表。
    val distinct = positive.distinct().sorted()
    // 不同值 >= 4 个时仍可能塌缩（OCR #R1-3）：重复值多时 t1/t2/t3 可能相等，
    // 或 t3 恰好等于最大值（如 [1,2,3,4,4,4]），此时 v<=t3 吞掉全部最大值，
    // 4 档永远用不到，最忙的日子被压成第 3 档。这类情况也改用按排名定级。
    val collapsed =
        distinct.isNotEmpty() &&
            (t1 >= t2 || t2 >= t3 || t3 >= distinct.last())
    if (distinct.size < 4 || collapsed) {
        // 按不同值的排名映射：1 个值→4，2 个值→2/4，3 个值→2/3/4；
        // 4 个及以上时按排名铺满 1..4，保证最大值必到 4、最高档不为空。
        val rank = distinct.withIndex().associate { (i, v) -> v to i }
        return { v ->
            when {
                v <= 0 -> {
                    0
                }

                distinct.size == 1 -> {
                    4
                }

                distinct.size < 4 -> {
                    val i = rank[v] ?: 0
                    (2 + i * 2 / (distinct.size - 1)).coerceIn(2, 4)
                }

                else -> {
                    val i = rank[v] ?: 0
                    (1 + i * 3 / (distinct.size - 1)).coerceIn(1, 4)
                }
            }
        }
    }
    return { v ->
        when {
            v <= 0 -> 0
            v <= t1 -> 1
            v <= t2 -> 2
            v <= t3 -> 3
            else -> 4
        }
    }
}

/**
 * 命中判定：floor 取整（toInt 向零截断会把标签区的点击算进第 0 行/列），
 * 且点必须落在格子本体内——格间隙（gap/rowGap）不算命中。
 */
internal fun hitCell(
    weeks: List<List<UsageHeatmapView.Cell?>>,
    x: Float,
    y: Float,
    leftPad: Int,
    topPad: Int,
    cellSize: Int,
    gap: Int,
    rowGap: Int,
): UsageHeatmapView.Cell? {
    if (weeks.isEmpty()) return null
    if (x < leftPad || y < topPad) return null
    val dx = x - leftPad
    val dy = y - topPad
    val ci = kotlin.math.floor(dx / (cellSize + gap)).toInt()
    val ri = kotlin.math.floor(dy / (cellSize + rowGap)).toInt()
    if (ci < 0 || ci >= weeks.size || ri < 0 || ri >= 7) return null
    // 落在格间隙里不算命中。
    if (dx - ci * (cellSize + gap) >= cellSize) return null
    if (dy - ri * (cellSize + rowGap) >= cellSize) return null
    return weeks[ci].getOrNull(ri)
}
