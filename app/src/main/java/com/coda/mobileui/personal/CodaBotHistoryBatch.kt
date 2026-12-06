package com.coda.mobileui.personal

/**
 * 「加载更早」的一批规划（#149）。
 *
 * 每批取的是剩余（更旧）消息里**较新**的一段，所以渲染时必须插到容器顶部，
 * 更旧的内容才会向上堆叠。原来插在锚点（加载按钮）之前，
 * 第二批起就排到了第一批下面，批次越多顺序越乱。
 *
 * 这里只做切片与位置判定，不碰 View，可以直接单测。
 *
 * 前置条件（OCR #944）：[remaining] 必须按**从旧到新**排列，且只含真实消息——
 * 不能混入页头/页脚这类合成元素。批次取的是 `takeLast(size)`，顺序反了或混入
 * 合成元素都会切错窗口，渲染出来的历史顺序与内容都不对（正是 #149 那类故障）。
 * 由调用方在拼装列表时保证；[plan] 不做重排，因为它无法判断元素的时间语义。
 */
internal data class CodaBotHistoryBatch<T>(
    val batch: List<T>,
    val remaining: List<T>,
) {
    /** 这一批取完后没有更早的了：调用方应移除「加载更早」按钮。 */
    val exhausted: Boolean get() = remaining.isEmpty()

    companion object {
        /** 新批一律插到顶部。写成常量是为了让测试能钉住这条规则。 */
        const val INSERT_INDEX = 0

        /**
         * 规划下一批。
         *
         * [remaining] 必须从旧到新排列（见类注释）：这里只按位置切尾部，
         * 顺序不对会切错窗口而不报错。
         */
        fun <T> plan(
            remaining: List<T>,
            batchSize: Int,
        ): CodaBotHistoryBatch<T> {
            // 批大小非法时退回 1：既不死循环，也不一次吞掉全部历史。
            val size = batchSize.coerceAtLeast(1)
            val batch = remaining.takeLast(size)
            return CodaBotHistoryBatch(batch, remaining.dropLast(batch.size))
        }
    }
}