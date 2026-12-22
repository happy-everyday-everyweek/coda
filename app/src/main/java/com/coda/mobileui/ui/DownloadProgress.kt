package com.coda.mobileui.ui

import java.util.Locale

/**
 * 下载进度日志行的文本与乱序判定（#1096）。
 *
 * 界面保持原来的「日志里一行进度」形式（见 [com.coda.mobileui.ProgressLogView] /
 * Compose 版 ProgressLog）：第一次进度回调时追加一行，之后原地改这一行的文字，
 * 不再每次追加——分块下载每 250ms 回调一次聚合值，逐条追加会把前面所有步骤
 * 挤出可视区，这正是 #1096 里「分块下载之后几乎不可用」的根源之一。
 *
 * 两个口径对着分块下载后的现象：
 *
 *  1. **不再显示百分比**：回调是各工作线程聚合后的快照，总量又可能未知；
 *     整数百分比在慢链路上长时间停在同一个数，还会在总量未知时把「0%」
 *     谎报给用户（原来的 `else 0`）。这里只写「已下载 X.X MB / 总量」——
 *     字节数每 250ms 都在动，永远不会停在同一个值，总量未知时写「总大小未知」。
 *  2. **同一行只增不减**：并发上报的帧投递顺序可能与计算顺序相反，回退的
 *     一帧整帧丢弃。
 *
 * 纯算术，不引用 Android 类型，可在 JVM 单测里直接驱动。
 */
object DownloadProgress {
    private const val MB = 1024.0 * 1024.0

    /** 已下载的 MB 数（保留一位小数，四舍五入）。 */
    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L) / MB)

    /**
     * 进度行文本。
     *
     * 总量未知（total <= 0）时不写总量，只写已下载多少；已知时写
     * 「已下载 X.X MB / Y.Y MB」。任何情况下都不出现百分比，杜绝 0% 的谎报。
     */
    fun labelOf(
        done: Long,
        total: Long,
    ): String {
        val bytes = done.coerceAtLeast(0L)
        if (total <= 0L) return "下载中（已下载 ${mb(bytes)} MB，总大小未知）"
        val totalBytes = total.coerceAtLeast(bytes)
        return "下载中（已下载 ${mb(bytes)} / ${mb(totalBytes)} MB）"
    }

    /**
     * 一行进度的乱序判定。
     *
     * 只在一个进度行的生命周期里用：进度行被替换（换源、重试、新阶段）时，
     * 调用方新建一个实例，因此不需要重启判定——日志形式下「新阶段=新行」，
     * 天然就是新的一轮，不用靠阈值去猜。
     */
    class ProgressLine {
        /** 已显示的最大已下载字节数，用来丢弃乱序到达的旧帧。 */
        private var peakBytes = -1L

        /**
         * 吃一次进度回调。
         *
         * 返回 null 表示这一帧是乱序到达的旧快照（比已显示的更少），界面应当原样不动。
         */
        fun render(
            done: Long,
            total: Long,
        ): String? {
            val bytes = done.coerceAtLeast(0L)
            if (peakBytes >= 0L && bytes < peakBytes) return null
            peakBytes = bytes
            return labelOf(bytes, total)
        }
    }
}
