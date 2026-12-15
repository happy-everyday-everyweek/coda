package com.coda.mobileui.ui

import java.util.Locale

/**
 * 下载进度该显示成什么（#1096）：纯算术，不引用 Android 类型，可在 JVM 单测里直接驱动。
 *
 * 抽出来的动机：「进度显示什么」原先写死在两处 Activity 的 onProgress 回调里，口径是
 * `val pct = if (total > 0) (done * 100 / total).toInt() else 0`。总大小未知时那句
 * `else 0` 会一直输出「下载中 0%（0.0/0.0 MB）」——数字一动不动、还谎报 0%，
 * 正是用户报的那个现象；进度条本身又被写死成不确定态，跟分块聚合进度毫无关系。
 *
 * 四条口径：
 *
 *  1. **总量未知（total <= 0）**：[percentOf] 返回 null，界面必须显示不确定态进度条，
 *     文本里不出现百分比（更不能是 0%）。弱网、探测阶段都走这里。
 *  2. **百分比保留一位小数**：几十上百 MB 的包，整数百分比 1% 就是一两个 MB，
 *     慢速链路上能停十几秒不动——用户看到的「数字长时间停在同一值」正是这个。
 *     一位小数让它在正常网速下每秒都在动，而视觉上仍然稳定。
 *  3. **同一轮下载里只增不减**：分块聚合值本身单调（[com.coda.mobileui.core.ChunkPlan.totalDone]
 *     把每块夹在 `[0, length]`，各块只增），但回调是多个工作线程各自读快照、
 *     再 post 到 UI 线程的，投递顺序可能与计算顺序相反，于是出现「done 比上一帧小
 *     一点点」。这种帧整帧丢弃，界面不回退。
 *  4. **done 掉到峰值一半以下 = 新的一轮**：换源、重试、分块退回单连接都从 0 附近
 *     重新开始。识别出来就清掉基准重新计，否则界面会卡在上一轮的高百分比上，
 *     直到新一轮追平它——「中断/重试后停在旧百分比」的成因就是这个。用「一半」
 *     而不是「任何回落」当阈值，是因为乱序帧的回退幅度受单次上报窗口限制
 *     （最多几百毫秒的字节量），不会掉到峰值一半；而真的重来一定接近 0。
 */
object DownloadProgress {
    /** 一次进度回调算出的展示值。 */
    data class Snapshot(
        /** 0..100 的整数百分比，喂给进度条；null 表示总大小未知，界面必须用不确定态。 */
        val percent: Int?,
        /** 进度行文本。总量未知时不含百分比。 */
        val label: String,
    )

    /**
     * 千分比 → 进度条用的整数百分比（向下取整）。
     *
     * 往下取而不是四舍五入：999 千分比（文本写 99.9%）若四舍五入会变成 100%，
     * 进度条先走满而下载还没完——正是 #1096 要消灭的「进度条说谎」。向下取整后
     * 只有 done 真正到 total（收尾帧，千分比 1000）才是 100%。
     *
     * [percentOf] 与 [Tracker.update] 都走这里，两处永远同一个取整口径。
     */
    private fun percentFromTenths(tenths: Int): Int = tenths / 10

    /**
     * 进度条用的整数百分比；总量未知返回 null（调用方据此选不确定态，不许退化成 0）。
     *
     * 只给单测和文档用：运行期走 [Tracker.update]，它复用同一套口径。
     */
    internal fun percentOf(
        done: Long,
        total: Long,
    ): Int? = tenthsOf(done, total)?.let(::percentFromTenths)

    /** 保留一位小数的百分比（如 42.7）；总量未知返回 null。 */
    fun tenthsOf(
        done: Long,
        total: Long,
    ): Int? {
        if (total <= 0L) return null
        // done 理论上不会超过 total，但聚合值来自多次独立读取，先夹再算。
        return (done.coerceIn(0L, total) * 1000L / total).toInt()
    }

    /** 进度行文本。总量未知时不写百分比，只写已下载多少。只给单测与文档用。 */
    internal fun labelOf(
        done: Long,
        total: Long,
    ): String = formatLabel(tenthsOf(done.coerceAtLeast(0L), total), done.coerceAtLeast(0L), total)

    /**
     * 进度行文本的唯一实现。
     *
     * [labelOf] 与 [Tracker.update] 都走这里：格式串只有一份，改措辞/单位不必两处同步
     * （之前 `Tracker.update` 里内联了一份一模一样的 `String.format`，容易悄悄漂移）。
     *
     * [tenths] 是「要显示」的千分比，可以比 `bytes/total` 算出来的略大——同一轮里
     * 只增不减，乱序旧帧被丢弃后显示值会短暂领先真实值。因此这里用调用方给的
     * [tenths] 而不是重新算，保证显示值与进度条用的是同一个数。
     */
    private fun formatLabel(
        tenths: Int?,
        bytes: Long,
        total: Long,
    ): String {
        if (tenths == null) return "下载中（已下载 ${size(bytes)}，总大小未知）"
        return String.format(
            Locale.US,
            "下载中 %.1f%%（%.1f/%.1f MB）",
            tenths / 10.0,
            bytes / MB,
            total / MB,
        )
    }

    private fun size(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / MB)

    private const val MB = 1024.0 * 1024.0

    /**
     * 一轮下载的进度基准。
     *
     * 只在 UI 线程使用（[com.coda.mobileui.ProgressLogView.setProgress] 在
     * runOnUiThread 里调用），因此不做同步。
     */
    class Tracker {
        /** 已见过的最大字节数，用来识别回落与重新开始。 */
        private var peakBytes = -1L
        private var lastTotal = -1L
        private var shownTenths: Int? = null

        /**
         * 吃一次进度回调。
         *
         * 返回 null 表示这一帧是乱序到达的旧快照（比已显示的更小），界面应当原样不动。
         */
        fun update(
            done: Long,
            total: Long,
        ): Snapshot? {
            val bytes = done.coerceAtLeast(0L)
            // 总量变了（换了源，清单给了不同大小）：一定是新的一轮。
            if (lastTotal >= 0L && total != lastTotal) reset()
            if (peakBytes >= 0L && bytes < peakBytes) {
                // 掉到峰值一半以下才是真的从头再来；否则只是乱序旧快照。
                if (bytes * 2 >= peakBytes) return null
                reset()
            }
            peakBytes = maxOf(peakBytes, bytes)
            lastTotal = total
            val tenths = tenthsOf(bytes, total)
            // 同一轮里再夹一道「只增不减」：进度条倒退比停在原地更像出错。
            val shown = if (tenths == null) null else maxOf(tenths, shownTenths ?: tenths)
            shownTenths = shown
            return Snapshot(shown?.let(::percentFromTenths), formatLabel(shown, bytes, total))
        }

        private fun reset() {
            peakBytes = -1L
            shownTenths = null
        }
    }
}
