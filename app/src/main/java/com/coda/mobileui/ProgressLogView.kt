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
import android.widget.ScrollView
import android.widget.TextView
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
     * MD3 不确定进度条。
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
                    bottomMargin = dp(10f)
                }
        }

    private val logColumn =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

    /**
     * 日志区。不用 ScrollView 限高——
     * LinearLayout.LayoutParams 上没有 maximumHeight 这个字段（那是
     * MaxHeightScrollView 才有的东西），直接写会编译不过。
     * 这里靠 maxLines 限制行数，行数有限自然就不会无限长，
     * 外层卡片本来也有滚动，不需要再套一层。
     */
    private val scroll =
        ScrollView(ctx).apply {
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            addView(logColumn)
        }

    /** 保留的最大行数。再多也不会让视图无限长。 */
    private val maxLines = 80

    /** 自动滚底是否已排队：高频 append 只保留一个待执行的 runnable。 */
    private var autoScrollPending = false

    init {
        view.addView(bar)
        view.addView(scroll)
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

    /** 过程结束：停掉进度条并移除它，只留日志。 */
    fun finish() {
        // 只置 GONE 的话位移动画还在跑、视图也一直挂在树上；
        // 按注释的语义真正停掉并移除（OCR medium）。
        bar.isIndeterminate = false
        (bar.parent as? ViewGroup)?.removeView(bar)
    }

    /**
     * 切成确定进度并更新（#1107）。
     *
     * 备份与导入的条目数在开始前就能数出来，用不确定态的游走条只能表达
     * 「在动」，表达不了「还剩多少」——几百 MB 的导出用户仍会觉得卡死。
     * 总量未知（比如包内没声明大小）时调用方应改用 [indeterminate]。
     *
     * 这里用 0..1000 的整数刻度：MD3 的进度值是 Int，直接把百分比当刻度
     * 会在 1% 以下全是 0；千分位足够细，也不至于每次回调都算浮点。
     */
    fun progress(fraction: Float) {
        if (bar.isIndeterminate) {
            bar.isIndeterminate = false
            // setProgressCompat 会缓存上一次的确定值：不归零的话，再次切回确定态时
            // 会从上次的残留值开始动画（而不是从 0），看起来像凭空跳了一格。
            bar.max = PROGRESS_SCALE
            bar.progress = 0
        }
        bar.setProgressCompat((fraction.coerceIn(0f, 1f) * PROGRESS_SCALE).toInt(), true)
    }

    /** 退回不确定态：总量未知时用，不能拿一个不动的 0% 冒充「有进度」。 */
    fun indeterminate() {
        if (!bar.isIndeterminate) {
            // 先在**仍处于确定态**时归零，再切形态：Material 的
            // BaseProgressIndicator.setProgress 在不确定态下会直接忽略并打一条
            // 告警日志，所以切完再赋 0 既清不掉缓存值、又每次切换都刷一条警告。
            bar.max = PROGRESS_SCALE
            bar.progress = 0
            bar.isIndeterminate = true
        }
    }

    /** 确定进度的刻度上限。 */
    private companion object {
        const val PROGRESS_SCALE = 1000
    }

    /**
     * 最后一行。
     *
     * 给「需要原地更新的那类行」用：调用方 append 一行拿到它的引用，
     * 之后直接改 text，不再追加。下载进度是典型场景——它一秒回调十几次，
     * 每次都追加会把前面所有步骤挤出可视区。
     */
    fun lastLine(): TextView? = logColumn.getChildAt(logColumn.childCount - 1) as? TextView
}
