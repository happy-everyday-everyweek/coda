package com.coda.mobileui

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import com.coda.mobileui.ui.DownloadProgress
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * 从主题里取一个颜色。
 *
 * 不用 MaterialColors.getColor：那个重载要求第一个参数是 View 或 Activity，
 * 传 Context 时推不出类型，会连带把它后面的 attr 引用一起报成 Unresolved。
 * TypedValue.resolveAttribute 是平台 API，只要 Context 就够。
 */
private fun themeColor(
    context: Context,
    attr: Int,
    fallback: Int,
): Int {
    val tv = TypedValue()
    if (!context.theme.resolveAttribute(attr, tv, true)) return fallback
    // 关键：主题里的 colorPrimary 值是 @color/xxx 引用，此时 tv.data 是
    // 资源 ID（形如 0x7f05xxxx），直接当颜色用会得到一个几乎全黑的 ARGB。
    // 必须按 tv.type 分情况解析：引用要再查一次资源表。
    return when {
        tv.type >= TypedValue.TYPE_FIRST_COLOR_INT &&
            tv.type <= TypedValue.TYPE_LAST_COLOR_INT -> {
            tv.data
        }

        tv.resourceId != 0 -> {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    context.resources.getColor(tv.resourceId, context.theme)
                } else {
                    @Suppress("DEPRECATION")
                    context.resources.getColor(tv.resourceId)
                }
            }.getOrDefault(fallback)
        }

        else -> {
            // 既不是颜色字面量也不是资源引用（比如 TYPE_NULL）：tv.data 通常是 0，
            // 直接当颜色用会得到全透明，必须退回 fallback（OCR medium）。
            fallback
        }
    }
}

/**
 * 带日志的进度面板。
 *
 * 网关加载与 APK 下载这类过程会连续产出很多行状态（挑源、测速、下载、
 * 校验、重试…）。之前的写法每次回调都 refreshContent 重画整张卡片，
 * 结果屏幕上永远只有最后一行——用户看不到「它到底卡在哪一步」。
 *
 * 进度条改用 Material3 的 LinearProgressIndicator。
 *
 * 【为什么换掉自绘】
 * 之前那段自绘的位移公式在相位切换处不连续：长度到最大值时，左端点会
 * 从 0 直接跳到 (w - len)，实测 549ms 与 550ms 之间左端跳变 379px，
 * 周期末尾再跳 818px。每轮循环两次瞬移，看起来就是「抽搐一下」。
 * 根因是用同一个 t 既算长度又算位置，两段方向相反时必然不连续。
 * 换成 MD3 组件后几何连续性由官方实现保证，不再自己维护动画曲线。
 *
 * 用 CONTINUOUS（连续型）：色块在轨道里变长变短、来回游走，就是系统
 * APK 安装界面那种形态。DISJOINT 是两段分离色块循环，观感不同。
 *
 * 【两种形态（#1096）】
 * 进度条默认是不确定态（转圈式游走），用于「总量还不知道」的阶段：镜像测速、
 * 探测、释放安装包内资产。一旦拿到确定的 done/total，[setProgress] 会把它切成
 * 确定态并走到对应比例——下载进度必须反映聚合后的真实进度，而不是一直空转。
 * 总大小未知时保持在不确定态，文本里不出现百分比（绝不显示 0%，那是谎报）。
 *
 * 进度行（百分比 + 已下载/总量）是面板自己的一块固定区域，不写进日志区：
 * 之前调用方把进度文本塞进日志最后一行再原地改，日志一多就被挤出可视区，
 * 而且每来一条新日志还得断开引用。现在它固定贴在进度条下面，永远看得见。
 *
 * 注意构造参数必须存成属性（private val ctx）：不存的写法下类体内
 * 没有 context 这个成员，TextView(context) 会直接报 Unresolved。
 */
class ProgressLogView(
    private val ctx: Context,
) {
    private val density = ctx.resources.displayMetrics.density

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private val onSurfaceVariant: Int =
        themeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)
    private val surfaceVariant: Int =
        themeColor(ctx, com.google.android.material.R.attr.colorSurfaceVariant, Color.DKGRAY)
    private val primary: Int =
        themeColor(ctx, androidx.appcompat.R.attr.colorPrimary, Color.WHITE)

    /** 整体容器：进度条 + 日志滚动区。直接把这个加进卡片。 */
    val view: LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

    /**
     * MD3 进度条：默认不确定态，拿到确定进度后切成确定态。
     *
     * 轨道厚度自己定：主题默认 4dp 但四周留白偏大，放进日志卡片会显得空。
     * 4dp 厚度配 2dp 圆角，与之前自绘的 3.5dp 视觉密度接近。
     */
    private val bar =
        LinearProgressIndicator(ctx).apply {
            // 形态用 DISJOINT：一段色块在轨道里变长变短、来回游走，
            // 就是「有条在走」的加载效果。
            //
            // 之前用的是 CONTIGUOUS，那是 MD3 的新形态：三条色段首尾拼接、
            // 各自长大缩小。传同一颜色时三段视觉上连成整条，
            // 参数又要求「圆角必须配 gap、至少 3 个颜色」，
            // 结果在真机上就是一条几乎静止的满轨黑条——截图里的样子。
            // 单色 + DISJOINT 没有这些约束，动画也明显。
            setIndicatorColor(primary)
            indeterminateAnimationType =
                LinearProgressIndicator.INDETERMINATE_ANIMATION_TYPE_DISJOINT
            isIndeterminate = true
            trackThickness = dp(4f)
            trackCornerRadius = dp(2f)
            // MD3 默认在轨道末端画一个小停靠点，短轨道上显得多余。
            trackStopIndicatorSize = 0
            setTrackColor(surfaceVariant)
            layoutParams =
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(6f)
                }
        }

    /**
     * 进度行：百分比 + 已下载/总量，固定贴在进度条下面。
     *
     * 独立成一块（而不是写进日志区）是这次的关键：日志一多，写在日志里的进度
     * 就会被挤出可视区，用户得往上翻才看得到——而进度正是这期间唯一想看的东西。
     */
    private val progressLine =
        TextView(ctx).apply {
            textSize = 13f
            setTextColor(onSurfaceVariant)
            setPadding(0, 0, 0, dp(8f))
            visibility = View.GONE
        }

    /** 进度回调的乱序/回退/换源判定，纯逻辑在 DownloadProgress.Tracker。 */
    private val tracker = DownloadProgress.Tracker()

    private val logColumn =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

    /**
     * 日志区。
     *
     * 用 [MaxHeightScrollView] 限高（而不是裸 ScrollView）：整个面板挂在卡片的
     * 滚动内容里，日志一长，外层滚动就会把顶部的进度条和进度行一起推出可视区——
     * 而进度正是下载期间用户唯一想看的东西（#1096「进度条要一直看得见」）。
     * 限高之后日志在自己内部滚，进度条与进度行留在原位不动。
     *
     * 上限取屏高的三分之一：卡片态高度约 0.61 屏，标题/进度条/进度行占掉一部分，
     * 剩下的给日志，正好一屏之内不用外层再滚。
     */
    private val scroll =
        MaxHeightScrollView(ctx).apply {
            isFillViewport = false
            maxHeightPx = (ctx.resources.displayMetrics.heightPixels / 3).coerceAtLeast(dp(120f))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            addView(logColumn)
        }

    /** 保留的最大行数。再多也不会让视图无限长。 */
    private val maxLines = 80

    /** 自动滚底是否已排队：高频 append 只保留一个待执行的 runnable。 */
    private var autoScrollPending = false

    /**
     * 这一轮是否已经结束（[finish] 调过）。
     *
     * 进度回调来自下载线程池，`onProgress` 里再 post 到 UI 线程；[finish] 则由
     * `Bg.run` 的后续在下载返回后 post。两者来自不同线程，投递顺序不保证：
     * 取消/关闭卡片时，某个工作线程的最后一次进度帧可能排在 [finish] 之后才被
     * 取出执行。那时进度条已经从视图树里摘掉，若还照常写进度行，就会留下一条
     * 「下载中 87%」却没有进度条的残影——正是这次要消灭的误导性终态（OCR medium）。
     */
    private var finished = false

    init {
        view.addView(bar)
        view.addView(progressLine)
        view.addView(scroll)
    }

    /**
     * 更新下载进度（#1096）。
     *
     * [done]/[total] 是聚合后的字节数，直接来自下载引擎的回调（分块并发时由
     * ChunkedFetch 把各块合成一个总数）。三种情况：
     *
     *  - [total] <= 0：总量未知，进度条保持不确定态，文本只写已下载字节数；
     *  - 正常推进：进度条切成确定态并走到对应比例；
     *  - 乱序旧快照（并发上报导致 done 回落一点点）：整帧丢弃，界面不回退。
     *
     * 换源/重试时 done 会掉回 0 附近，Tracker 会把它当成新的一轮重新计百分比，
     * 否则进度会一直停在上一轮的高位。
     *
     * [finish] 之后再来的帧直接丢弃，不再改动界面。
     *
     * 必须在 UI 线程调用。
     */
    fun setProgress(
        done: Long,
        total: Long,
    ) {
        // 结束之后到达的帧整帧丢弃：进度条已摘掉，再写进度行只会留下残影。
        if (finished) return
        val snap = tracker.update(done, total) ?: return
        progressLine.text = snap.label
        progressLine.visibility = View.VISIBLE
        val pct = snap.percent
        if (pct == null) {
            // 总量未知：不确定态。绝不能把 progress 置 0 再当确定态显示——
            // 那就是用户报的「一直显示 0%」。
            if (!bar.isIndeterminate) bar.isIndeterminate = true
        } else {
            if (bar.isIndeterminate) bar.isIndeterminate = false
            // 走 compat 版：MD3 会把它动画过渡到目标值，分块跳变不会一格一格地硬切。
            // [pct] 由 DownloadProgress 向下取整得到：文本 99.9% 时条走 99，
            // 只有 done 真正到 total 才 100%，不会出现条先走满而下载没完。
            bar.setProgressCompat(pct, true)
        }
    }

    /**
     * 追加一行。
     *
     * @param text 这一行的内容
     * @param emphasis true 表示这是「结果行」（成功/失败），用主色强调
     */
    fun append(
        text: String,
        emphasis: Boolean = false,
    ) {
        if (text.isBlank()) return
        val line =
            TextView(ctx).apply {
                this.text = text
                textSize = 12f
                setTextColor(if (emphasis) primary else onSurfaceVariant)
                setPadding(0, dp(2f), 0, dp(2f))
                // 长行（比如带 URL 的）要能折行，不能横向溢出。
                setLineSpacing(0f, 1.15f)
            }
        logColumn.addView(line)
        // 超出上限时从头部删，保留尾部（最新的信息最有用）。
        while (logColumn.childCount > maxLines) {
            logColumn.removeViewAt(0)
        }
        // 只在用户本来就贴着底部时才跟随滚动：他往上翻看旧步骤时，新行不能
        // 把视口拽回底部。下载进度一秒十几次回调，多个 append 共用一个待执行的
        // runnable，避免每行都排一次 fullScroll（OCR medium）。
        if (!scroll.canScrollVertically(1) && !autoScrollPending) {
            autoScrollPending = true
            scroll.post {
                autoScrollPending = false
                scroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    /**
     * 过程结束：停掉进度条、收起进度行，只留日志。
     *
     * 进度行也要一起收：留着最后一帧「下载中 87%」和下面的「已交给系统安装器」
     * 并排，等于告诉用户下载还没完。
     */
    fun finish() {
        // 先置位：之后到达的进度帧一律丢弃（见 finished 的说明）。
        finished = true
        // 只置 GONE 的话位移动画还在跑、视图也一直挂在树上；
        // 按注释的语义真正停掉并移除（OCR medium）。
        bar.isIndeterminate = false
        (bar.parent as? ViewGroup)?.removeView(bar)
        progressLine.visibility = View.GONE
    }
}
