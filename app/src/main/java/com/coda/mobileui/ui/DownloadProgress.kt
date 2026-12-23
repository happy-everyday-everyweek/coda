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
 * 同时解决两处让数字停住/说谎的问题：
 *
 *  1. **百分比改到 0.1% 精度**：回调是各工作线程聚合后每 250ms 一次的快照，
 *     整数百分比（原来的 `done * 100 / total`）在慢链路上会长时间停在同一
 *     个数。一位小数让几 KB 的增量也能让数字动起来。保留原日志行的
 *     「下载中 X.X%（已下载/总量 MB）」形式。
 *  2. **总量未知不写百分比**：total <= 0 时原代码 `else 0` 会一直显示
 *     「0%」——既停住又谎报。此时写成「已下载 X.X MB，总大小未知」。
 *     已知总量时百分比继续显示（按原需求）。
 *
 * 乱序：并发上报的帧投递顺序可能与计算顺序相反，回退的一帧整帧丢弃。
 *
 * 纯算术，不引用 Android 类型，可在 JVM 单测里直接驱动。
 */
object DownloadProgress {
    private const val MB = 1024.0 * 1024.0

    /** 已下载的 MB 数（保留一位小数，四舍五入）。 */
    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L) / MB)

    /**
     * 百分比（保留一位小数）；总量未知（total <= 0）返回 null。
     *
     * 向下取整到 0.1%：999/1000 的进度文本是 99.9%，不能因为四舍五入显示成
     * 100.0%——「进度条说谎」正是 #1096 要消灭的。只有 done 真正到 total 才是 100.0%。
     */
    fun percentOf(
        done: Long,
        total: Long,
    ): Double? {
        if (total <= 0L) return null
        val tenths = (done.coerceIn(0L, total) * 1000L / total).toInt()
        return tenths / 10.0
    }

    /**
     * 进度行文本，保留原日志行的「百分比 + 字节」形式。
     *
     * 百分比到 0.1% 精度（慢链路上几 KB 的增量也能让数字变化）；总量未知时
     * 不写百分比，写成「已下载 X.X MB，总大小未知」——绝不出现 0%。
     */
    fun labelOf(
        done: Long,
        total: Long,
    ): String {
        val bytes = done.coerceAtLeast(0L)
        val pct = percentOf(bytes, total)
        if (pct == null) return "下载中（已下载 ${mb(bytes)} MB，总大小未知）"
        // 显示真实 total，不要用 coerceAtLeast 把总量改写成 done——过冲帧时那会
        // 伪造成一个「恰好」的总量，与百分比口径各说各话（OCR medium）。
        return String.format(Locale.US, "下载中 %.1f%%（%.1f/%.1f MB）", pct, bytes / MB, total / MB)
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
            // 显式重启帧（Downloader 换单连接重下时发出的 done=0）：
            // 同一 URL 重下不会有 onLog 换行信号，这里要当新的一轮重置基线。
            if (peakBytes > 0L && bytes == 0L) {
                peakBytes = 0L
                return labelOf(bytes, total)
            }
            if (peakBytes >= 0L && bytes < peakBytes) return null
            peakBytes = bytes
            return labelOf(bytes, total)
        }

        /**
         * 新进度行的第一帧：返回非 null 文本并记下基线。
         *
         * 新实例没有历史峰值，首帧不可能被当成旧帧丢弃；调用方不需要再判空
         * （OCR low：`fresh.render(...) ?: return` 是永远走不到的分支）。
         */
        fun start(
            done: Long,
            total: Long,
        ): String {
            val bytes = done.coerceAtLeast(0L)
            peakBytes = bytes
            return labelOf(bytes, total)
        }
    }
}
