package com.coda.mobileui.workspace

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.coda.mobileui.R
import java.util.WeakHashMap

/**
 * 工作区统一的动效语言。
 *
 * 数值全部对齐抽屉展开那一套：缓动 PathInterpolator(0.2, 0, 0, 1)，快起慢收。
 * 时长分四档，任何新加的交互动效都应该从这里取，避免每处各写一个数字。
 */
internal object Motion {
    /** 按下、松开这类即时反馈。 */
    const val TAP_MS = 90L

    /** 回弹、状态切换。 */
    const val SETTLE_MS = 140L

    /** 面板进出、内容替换。 */
    const val PANEL_MS = 200L

    /** 大面板展开这类幅度较大的动作。 */
    const val LARGE_MS = 260L

    /** 标准缓动，与抽屉展开一致。 */
    val standard: TimeInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    /**
     * 回弹用的缓动：起步比 standard 更快、收尾更长，视觉上与 standard 可区分。
     * 原先控制点与 standard 完全一致，传 settle 与传 standard 没有任何差别（#542）。
     */
    val settle: TimeInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
}

// 按下反馈的按视图状态。用弱引用表而不是 tag：tag 的键必须是资源 id，本文件外
// 的新增资源不在本次改动范围（ids.xml 只有 coda_press_settling / coda_height_animator）。
// 两者都只在主线程读写，视图被回收后条目随之消失，不会泄漏。
// fadeBaselines：叶子内容按下前的透明度基线（OCR）：恢复时不能硬编码回 1f，
// 否则外部设置的半透明——禁用态、占位内容、外部淡入——会被冲掉。
// pressActive：显式按压标记（OCR high）：从 scale 推断按压态不可靠（见 releasePress）。
private val fadeBaselines = WeakHashMap<View, Float>()
private val pressActive = WeakHashMap<View, Boolean>()

/**
 * 按下时叶子应压暗到的透明度：基线 × 按压深度。
 * [recordBaseline] 为 false（回弹未完成时再次按下）沿用旧基线：此刻 alpha 还在
 * 回弹半路，重新记录会把中间值当成基线，快速连点几次内容会永久停在半透明。
 * 基线缺失时按当前值补记一次。
 */
private fun pressedAlphaOf(
    v: View,
    pressedAlpha: Float,
    recordBaseline: Boolean,
): Float {
    if (recordBaseline || !fadeBaselines.containsKey(v)) fadeBaselines[v] = v.alpha
    return (fadeBaselines[v] ?: 1f) * pressedAlpha
}

/** 恢复时叶子应回到的透明度：有基线用基线，没有（没淡过）就回到 1f。 */
private fun restoredAlphaOf(v: View): Float = fadeBaselines[v] ?: 1f

/**
 * 给一个可点区域加按下反馈。
 *
 * 按下缩到 [pressedScale]、回弹时恢复；同时把内容的透明度压低一点（[pressedAlpha]），
 * 两层叠加在深色底上也看得出来。返回 false 让点击与长按继续正常派发。
 *
 * 限制（OCR）：本函数会覆盖宿主已有的 OnTouchListener——平台取不出旧监听器，
 * 无法链式转发；并会强制 [isClickable] = true。宿主已有自己的触摸处理
 * （拖拽排序、侧滑、自定义手势）或刻意保持不可点击时，不要叠加本反馈。
 */
internal fun View.pressFeedback(
    pressedScale: Float = 0.97f,
    pressedAlpha: Float = 0.72f,
) {
    // 宿主不可点击时 View.onTouchEvent 对 DOWN 返回 false，父容器就不再派发后续事件，
    // UP/CANCEL 永远收不到，按压态会粘住（#539）。这里保证宿主能吃到整套手势。
    isClickable = true
    setOnTouchListener { v, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 回弹在途时基线沿用旧值（OCR）：此刻内容 alpha 还在回弹半路，
                // 重新记录会把中间值当成基线，快速连点几次内容会停在半透明。
                val wasSettling = v.getTag(R.id.coda_press_settling) != null
                // 显式按压标记（OCR high）：叶子视图的 scale 判断不可靠，快速
                // 点按动画也来不及前进一帧，松开时不能只靠 scale 推断按压态。
                pressActive[v] = true
                v.animate().cancel()
                if (v is ViewGroup) {
                    v
                        .animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(Motion.TAP_MS)
                        .setInterpolator(Motion.standard)
                        .start()
                    // 缩放看的是整块，透明度看的是内容：卡片底色很淡时只缩不放透明度会不明显。
                    fadeContent(v, pressedAlpha, Motion.TAP_MS, recordBaseline = !wasSettling)
                } else {
                    // 叶子视图（OCR high）：scale 与 alpha 共用同一个 ViewPropertyAnimator，
                    // 且 setListener 是实例级共享的，分开两次 start 会让两层动画互相
                    // 干扰监听器与取消语义；必须合成一条链一次 start。
                    v
                        .animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .alpha(pressedAlphaOf(v, pressedAlpha, recordBaseline = !wasSettling))
                        .setDuration(Motion.TAP_MS)
                        .setInterpolator(Motion.standard)
                        .start()
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // 手指拖出边界：视觉上应当立刻恢复，而不是等一个可能不会来的 UP。
                if (!isInsideBounds(v, ev)) releasePress(v)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                releasePress(v)
            }
        }
        // 返回 false 让点击与长按继续派发；宿主已 isClickable，事件链不会断。
        false
    }
}

/** 触点是否仍在视图范围内。 */
private fun isInsideBounds(
    v: View,
    ev: MotionEvent,
): Boolean = ev.x >= 0 && ev.y >= 0 && ev.x < v.width && ev.y < v.height

/**
 * 恢复到未按下的形态；重复调用无副作用。
 *
 * MOVE 拖出边界会连续触发（OCR #821）：每次都 cancel+重启会让回弹
 * 动画永远从第 0 帧开始、从不前进。已在恢复态（scale==1 且无在途
 * 按压动画）时直接返回。
 */
private fun releasePress(v: View) {
    // 只看恢复态标记（OCR r10 high）：settle 在途时 scaleX != 1，按缩放值判
    // 会让每次越界 MOVE 都 cancel+重启，回弹永远从第 0 帧开始。
    if (v.getTag(R.id.coda_press_settling) != null) return
    val wasPressed = pressActive.remove(v) ?: false
    // 不能只看 scale（OCR high）：叶子视图的 alpha 与 scale 共用同一个
    // ViewPropertyAnimator，动画未推进时 scale 还停在 1f；快速点按（DOWN/UP
    // 同帧）也来不及前进。按过没有用显式标记判断，scale 只兜底外部干扰的老场景。
    if (!wasPressed && v.scaleX == 1f && v.scaleY == 1f) return
    v.setTag(R.id.coda_press_settling, true)
    v.animate().cancel()
    // 叶子视图（OCR high）：恢复 alpha 必须与回弹缩放在同一条链上一次 start——
    // setListener 是 ViewPropertyAnimator 实例级共享的，两条链会互相串监听器。
    // 容器宿主的 alpha 仍不动——它可能被切页淡入等外部动画占用（#541），
    // 内容层走 fadeContent。
    val leafAlpha = if (v is ViewGroup) null else restoredAlphaOf(v)
    val settle =
        v
            .animate()
            .scaleX(1f)
            .scaleY(1f)
    if (leafAlpha != null) settle.alpha(leafAlpha)
    settle
        .setDuration(Motion.SETTLE_MS)
        .setInterpolator(Motion.settle)
        // withEndAction 只在自然完成时跑（OCR r10）：快速再按下或同视图
        // 其它动画会 cancel，标记不清就永远早退、按压反馈再也不恢复。
        // 监听器在 end 清标记与自身（cancel 路径平台会续派 end）。
        .setListener(
            object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    v.animate().setListener(null)
                    v.setTag(R.id.coda_press_settling, null)
                }
            },
        )
        .start()
    if (v is ViewGroup) {
        fadeContent(v, 1f, Motion.SETTLE_MS, recordBaseline = false)
    }
}

/**
 * 按下反馈的透明度层（容器宿主）。
 *
 * 原先 `v as? ViewGroup ?: return` 让 TextView/ImageView 这类叶子视图完全没有
 * alpha 反馈；ViewGroup 也只淡直接子视图，嵌套层级会出现「外框淡了内容没淡」（#541）。
 * 这里递归到全部后代。叶子宿主不再走这里：叶子没有后代，而它的 alpha 与 scale
 * 共用同一个 ViewPropertyAnimator（OCR high），必须在调用方合成一条链
 * （见 pressFeedback 的 ACTION_DOWN）。
 * 容器自身的 alpha 仍不动——它可能被切页淡入等外部动画占用。
 *
 * [recordBaseline] 为 true（按下）时记录各叶子的基线透明度；恢复时回到基线
 * 而不是硬编码 1f，外部设置的半透明（禁用态、占位内容）不被冲掉（OCR）。
 */
private fun fadeContent(
    v: ViewGroup,
    alpha: Float,
    duration: Long,
    recordBaseline: Boolean,
) {
    for (i in 0 until v.childCount) {
        fadeTarget(v.getChildAt(i), alpha, duration, recordBaseline)
    }
}

/** 递归淡一个目标：容器继续往下走，叶子改自身。 */
private fun fadeTarget(
    v: View,
    alpha: Float,
    duration: Long,
    recordBaseline: Boolean,
) {
    if (v is ViewGroup && v.childCount > 0) {
        for (i in 0 until v.childCount) fadeTarget(v.getChildAt(i), alpha, duration, recordBaseline)
        return
    }
    // 按下按「基线 × 按压深度」压暗，恢复回基线（OCR）：叶子可能自带半透明，
    // 统一写成绝对值会把外部状态冲掉。
    val target = if (alpha < 1f) pressedAlphaOf(v, alpha, recordBaseline) else restoredAlphaOf(v)
    v
        .animate()
        .alpha(target)
        .setDuration(duration)
        .setInterpolator(Motion.standard)
        .start()
}

/**
 * 摘掉本视图 ViewPropertyAnimator 上的监听器（#784）。
 *
 * `animate()` 返回的是**每视图常驻**的 ViewPropertyAnimator，`setListener` 设上去
 * 不会自动清除。不摘的话，之后任何一次 `animate()`（包括别的动画开头的 cancel）
 * 都会重跑这个旧闭包：enterFrom 的 settle 会把 alpha 拉回 1 让退场失效，
 * crossFadeText 的 applyNow 会把文本改回上一次的 newText。
 * 每个回调进来第一件事就是摘掉自己，保证只作用于本次动画。
 */
private fun View.clearAnimatorListener() {
    animate().setListener(null)
}

/**
 * 让一行文字换新内容时有一点反馈：先淡下去、改字、再淡回来。
 *
 * 用于底栏的标签数量、状态提示这类"数字变了但没有动画"的位置。
 */
internal fun TextView.crossFadeText(
    newText: CharSequence,
    duration: Long = 110L,
) {
    // 先取消再比较（OCR high）：text==newText 早退时，在途 crossFade 的取消
    // 闭包仍会在之后把旧的 newText 写进来并胜出。先 cancel 冲掉挂起的
    // applyNow(false)（它会更新 text），比较才基于最新文本。
    animate().cancel()
    if (text == newText) return
    // withEndAction 只在正常结束时执行：动画被取消（列表行回收、视图 detach、
    // 竞争动画）时不会触发，视图就永久停在 alpha=0、文本还是旧的。
    // 这里把取消也当成一次收尾，且只应用一次。
    var applied = false

    fun applyNow(fadeIn: Boolean) {
        if (applied) return
        applied = true
        text = newText
        if (!fadeIn) {
            // 被取消：直接落到可见终态，不再补淡入，避免又一次被取消
            alpha = 1f
            return
        }
        animate()
            .alpha(1f)
            .setDuration(duration)
            .setInterpolator(Motion.standard)
            // 淡入也要有取消终态（OCR）：别的动画（pressFeedback、enterFrom、
            // exitTo、下一次 crossFadeText）开头的 animate().cancel() 会把它停在
            // 半路透明度上没人收尾。cancel 后平台会续派 end，这里统一在 end 落回
            // 可见终态；#784：回调第一件事是摘掉自己。
            .setListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        clearAnimatorListener()
                        alpha = 1f
                    }
                },
            ).start()
    }

    animate()
        .alpha(0f)
        .setDuration(duration)
        .setInterpolator(Motion.standard)
        .setListener(
            object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    clearAnimatorListener()
                    applyNow(true)
                }

                override fun onAnimationCancel(animation: Animator) {
                    clearAnimatorListener()
                    applyNow(false)
                }
            },
        ).start()
}

/**
 * 视图以"从某处出现"的方式入场：透明度 + 轻微位移，位移方向由 [translationY] 决定。
 *
 * 每帧都重新读一次当前高度不可靠（刚 addView 时还是 0），所以位移用固定 dp 值。
 */
internal fun View.enterFrom(
    offsetYPx: Float,
    duration: Long = Motion.PANEL_MS,
) {
    // 先摘监听器再取消（OCR medium）：视图正处于 exitTo 时，animate().cancel()
    // 会同步派发退场监听器的 cancel 路径，fire() 把 stale 的 after（清理/导航）
    // 跑掉。摘掉后取消静默，再手动清退场标记，之后的 exitTo 不会被陈旧标记挡住。
    clearAnimatorListener()
    animate().cancel()
    exitingViews.remove(this)
    alpha = 0f
    translationY = offsetYPx

    // 取消同样要落到终态：否则视图会停在一半的透明度/位移上，后续页面看着像没画完。
    fun settle() {
        alpha = 1f
        translationY = 0f
    }
    animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(duration)
        .setInterpolator(Motion.standard)
        .setListener(
            object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    clearAnimatorListener()
                    settle()
                }

                override fun onAnimationCancel(animation: Animator) {
                    clearAnimatorListener()
                    settle()
                }
            },
        ).start()
}

// 退场标记（OCR high）：fired 只覆盖单次 exitTo 调用——同一视图连续两次退场
// （第二次的 animate().cancel() 会同步触发第一次的 after）会把清理/导航跑两遍。
// 用弱引用表按视图去重，同样是因为 tag 键必须新增资源 id，本次不动 ids.xml。
private val exitingViews = WeakHashMap<View, Boolean>()

/** 视图淡出并轻微位移后退场，结束后执行 [after]。 */
internal fun View.exitTo(
    offsetYPx: Float,
    duration: Long = Motion.SETTLE_MS,
    after: (() -> Unit)? = null,
) {
    // 已在退场中：不重启动画、不再 fire，等第一次退场收尾即可。
    if (exitingViews.containsKey(this)) return
    exitingViews[this] = true
    val view = this
    animate().cancel()
    // withEndAction 在取消时不执行，after 里的清理与后续导航就永远丢了。
    // 把取消也当成一次结束，after 只跑一次。
    var fired = false

    fun fire() {
        if (fired) return
        fired = true
        // 先清标记再执行 after：after 里若对同一视图再次 exitTo（罕见）不会被挡。
        exitingViews.remove(view)
        after?.invoke()
    }
    animate()
        .alpha(0f)
        .translationY(offsetYPx)
        .setDuration(duration)
        .setInterpolator(Motion.standard)
        .setListener(
            object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    clearAnimatorListener()
                    fire()
                }

                override fun onAnimationCancel(animation: Animator) {
                    // 取消不是终态：视图会停在中间透明度/位移，而 after() 可能只做清理，
                    // 结果就是半透明的残影留在界面上。像 enterFrom 一样先落到终态
                    // （完全淡出 + 位移到位）再收尾（OCR #952）。
                    view.alpha = 0f
                    view.translationY = offsetYPx
                    clearAnimatorListener()
                    fire()
                }
            },
        ).start()
}

/**
 * 高度从 0 长到内容高度（或反向），用于"展开一段说明"这类不改变页面结构的小展开。
 *
 * 结束后把高度交回 WRAP_CONTENT，避免后续内容变化被固定值锁死。
 */
internal fun View.animateHeightTo(
    show: Boolean,
    duration: Long = Motion.PANEL_MS,
) {
    val params = layoutParams ?: return
    // 反复点击时上一个动画还在跑：不取消就会有两个 updateListener 同时写 height，
    // 视图停在中间高度，且后一个动画的 start 取自被打断的瞬时值（#540）。
    //
    // 必须**先清 tag 再 cancel**（#785）：ValueAnimator.cancel() 同步派发
    // onAnimationCancel + onAnimationEnd，旧监听器里的 `getTag(...) !== animation`
    // 守卫如果此刻还读到旧 animator 就会通过，于是被取消的动画把自己的陈旧终态
    // （height=0 / visibility=GONE）写回去，快速收起→展开后面板反而是隐藏的。
    val old = getTag(R.id.coda_height_animator) as? ValueAnimator
    setTag(R.id.coda_height_animator, null)
    old?.cancel()

    // 宽度为 0（还没布局、或处于 GONE）时 EXACTLY(0) 会量出 0 高度，
    // 展开后内容完全不显示（#537）。退回父容器可用宽度，再不行用 UNSPECIFIED。
    val parentWidth = (parent as? View)?.width ?: 0
    val widthSpec =
        when {
            width > 0 -> View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            parentWidth > 0 -> View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.AT_MOST)
            else -> View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        }
    // 起点必须在放开测量**之前**取（OCR #821）：show 分支的 measure 会把
    // measuredHeight 覆盖成目标高度，之后再读 start==target，展开动画
    // 被下面的早退直接吞掉。
    // params.height 有具体值时以它为准（OCR）：GONE 视图父容器不会再测量它，
    // measuredHeight 停在上一次可见时的陈旧值——收起后（height=0 且 GONE）再
    // 展开，取陈旧值会 start==target，展开被下面的早退吞成瞬移。
    // WRAP_CONTENT/MATCH_PARENT（负值）没有当前值可依，才退回 measuredHeight。
    val start = if (params.height >= 0) params.height else measuredHeight.coerceAtLeast(0)
    val target =
        if (show) {
            // 量之前先把高度放开，否则 WRAP_CONTENT 之外的固定值会限制测量结果。
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT
            layoutParams = params
            measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            measuredHeight
        } else {
            0
        }
    if (show) {
        params.height = start
        layoutParams = params
        visibility = View.VISIBLE
    }
    // 目标与起点相同（例如内容量出 0）时直接落终态，避免一个什么都不做的动画。
    if (target == start) {
        params.height = if (show) ViewGroup.LayoutParams.WRAP_CONTENT else 0
        layoutParams = params
        visibility = if (show) View.VISIBLE else View.GONE
        return
    }
    val animator = ValueAnimator.ofInt(start, target)
    setTag(R.id.coda_height_animator, animator)
    animator.apply {
        this.duration = duration
        interpolator = Motion.standard
        addUpdateListener { a ->
            val h = a.animatedValue as Int
            val p = layoutParams ?: return@addUpdateListener
            p.height = h
            layoutParams = p
        }
        addListener(
            object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 被新动画取消时不要落终态：否则会用旧目标覆盖新动画的意图（#540）。
                    if (getTag(R.id.coda_height_animator) !== animation) return
                    setTag(R.id.coda_height_animator, null)
                    val p = layoutParams ?: return
                    p.height = if (show) ViewGroup.LayoutParams.WRAP_CONTENT else 0
                    layoutParams = p
                    visibility = if (show) View.VISIBLE else View.GONE
                }
            },
        )
        start()
    }
}

/**
 * 把一行做成可点的卡片行，并附带按下反馈。
 * 注意（OCR）：pressFeedback 会覆盖行上已有的 OnTouchListener 并强制可点击，
 * 行需要自己的触摸处理时不要用本函数。
 */
internal fun LinearLayout.asPressable(): LinearLayout =
    apply {
        isClickable = true
        pressFeedback()
    }
