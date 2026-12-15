package com.coda.mobileui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.coda.mobileui.core.PetMood
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy

/**
 * 输入框上方的宠物提示条。
 *
 * 它是**常驻**的：跟原项目一样，空闲时也在，会呼吸、眨眼、左右张望，久了我还会打瞌睡。
 * 有事情发生时切到对应状态并在旁边补一句话；事情结束后回到空闲，而不是整条消失。
 *
 * 之前这里是"有事才出现、没事就收起"，与用户要的"Pet 是常驻核心功能"不符，
 * 也正是"任何界面都看不见"的直接原因之一。
 */
class PetBar(
    context: Context,
) : LinearLayout(context) {
    private val pet = PetView(context)

    /**
     * 皮肤请求令牌：每次 applySkin 自增，只有最新一次的结果才会被应用（OCR #922 high）。
     *
     * 后台解析可能乱序完成（先发的任务后回来），没有令牌时「后完成者胜」，
     * 快速连续切换形象会让界面停在中间某个过期皮肤上。
     */
    private var skinToken = 0
    private val bubble = TextView(context)
    private val row = LinearLayout(context)

    /** 显示时回调，方便外面把上下间距一起展开。 */
    var onShownChanged: ((Boolean) -> Unit)? = null

    private var pendingDismiss: Runnable? = null

    /** 承载本条的容器。常驻显示，挂上后保持可见。 */
    private var host: ViewGroup? = null

    init {
        orientation = VERTICAL
        setPadding(0, 0, 0, 0)
        // 常驻：一创建就可见，不靠事件驱动
        visibility = View.VISIBLE

        row.orientation = HORIZONTAL
        row.gravity = Gravity.BOTTOM or Gravity.START
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

// 宠物宽度固定，高度按皮肤比例自适应（18×16 的网格大约是 44dp 高）
        pet.layoutParams = LayoutParams(dp(46), LayoutParams.WRAP_CONTENT)
        row.addView(pet)

        bubble.apply {
            textSize = 12.5f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(12), dp(6))
            background = pill(null)
            visibility = View.GONE
            val lp = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            lp.marginStart = dp(2)
            lp.bottomMargin = dp(6)
            layoutParams = lp
        }
        row.addView(bubble)

        pet.onMoodChanged = { mood -> onMood(mood) }
    }

    /**
     * 注入皮肤。
     *
     * 原项目的五个形象各有自己的调色板，颜色全写在 manifest 里，所以这里不再注入主题色；
     * 保留签名只是为了少改调用点。
     *
     * 解析在后台线程做（#922）：PetSkins.resolve 会读皮肤目录，主线程调会掉帧。
     * 结果回到主线程再应用；期间沿用当前皮肤，不闪空白。
     */
    fun applySkin(
        ctx: Context,
        skinId: String,
        accent: Int = 0,
        accentLight: Int = 0,
        accentSoft: Int = 0,
    ) {
        val app = ctx.applicationContext
        // 令牌在主线程自增、在回调（也回到主线程）里比对，无需 volatile。
        val token = ++skinToken
        PetSkins.resolveCooperatively(app, skinId, isCancelled = { token != skinToken }) { skin ->
            // 迟到的旧请求直接丢弃：只有最新一次 applySkin 的结果能落到视图上。
            // 不按 isAttachedToWindow 过滤（OCR #922 medium）：applySkin 常在挂载前调用
            // （onCreate/onStart），过滤掉会让解析结果永远落不到视图上；往视图写皮肤
            // 是幂等的，挂载后照常显示。占位皮肤也不覆盖已渲染的真实形象
            // （空调色板会把宠物清空，OCR #922 high），判定规则统一在 PetSkinsThreadPolicy。
            if (token == skinToken && PetSkinsThreadPolicy.shouldApply(pet.skin, skin)) {
                pet.skin = skin
            }
        }
    }

    fun petView(): PetView = pet

    // ---------------------------------------------------------------- 对外

    /** 开始跑任务。text 是当前动作，例如"正在读文件"。 */
    fun showRunning(text: String) {
        show(text, PetMood.RUNNING, tint = null)
    }

    /**
     * 只换文字，不动状态。
     *
     * 一个回合里工具会连续切换（读文件 → 改文件 → 跑命令），每次都重播进场动画
     * 会显得很吵。已经在运行中时走这条路径，只把气泡文字换掉。
     */
    fun updateText(text: String) {
        pendingDismiss?.let { removeCallbacks(it) }
        pendingDismiss = null
        bubble.text = text
        bubble.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        // 文字长短变了行数会变，高度是固定值时会裁掉第二行，这里按新内容重新量一次。
        relayoutToContent()
    }

    /**
     * 把高度交回 WRAP_CONTENT，让正常测量流程按当前内容重算（不动画）。
     *
     * 显示期间文字变了（"读取文件" → "编辑文件：PetBar.kt"）时行数会变，
     * 固定高度会裁掉第二行。这里不手动 measure：测量结果没人用，真正生效的是
     * WRAP_CONTENT + requestLayout；在布局流程之外量还可能和父容器算出的尺寸不一致。
     */
    private fun relayoutToContent() {
        post {
            if (layoutParams.height != LayoutParams.WRAP_CONTENT) {
                layoutParams.height = LayoutParams.WRAP_CONTENT
            }
            requestLayout()
        }
    }

    /** 需要用户确认。 */
    fun showWaiting(text: String) {
        show(text, PetMood.WAITING, tint = 0xFFFF9F0A.toInt())
    }

    /** 做完了。文字停留几秒后清掉，但宠物本体继续在（它会自己回到空闲）。 */
    fun showDone(text: String) {
        show(text, PetMood.DONE, tint = 0xFF34C759.toInt())
        clearTextLater(6000)
    }

    /** 出错。 */
    fun showError(text: String) {
        show(text, PetMood.ERROR, tint = 0xFFFF3B30.toInt())
        clearTextLater(9000)
    }

    /**
     * 回到空闲。
     *
     * 只清气泡文字并把表情切回 idle；宠物本体继续显示，不会整条消失。
     * 名字保留 hideNow 以免改动调用点，但它不再隐藏任何东西。
     */
    fun hideNow() {
        pendingDismiss?.let { removeCallbacks(it) }
        pendingDismiss = null
        clearBubble()
        pet.setMood(PetMood.IDLE, animate = false)
    }

    private fun clearTextLater(delayMs: Long) {
        pendingDismiss?.let { removeCallbacks(it) }
        val r =
            Runnable {
                pendingDismiss = null
                // 只清文字，宠物继续；它自己会从 done/error 回到空闲
                clearBubble()
            }
        pendingDismiss = r
        postDelayed(r, delayMs)
    }

    /** 离开窗口时取消还没到点的清字任务，别让它留在队列里，等重新附着后再把新气泡清掉。 */
    override fun onDetachedFromWindow() {
        pendingDismiss?.let { removeCallbacks(it) }
        pendingDismiss = null
        super.onDetachedFromWindow()
    }

    /** 清掉气泡文字，并把行高收回仅宠物的高度。 */
    private fun clearBubble() {
        bubble.text = ""
        bubble.visibility = View.GONE
        relayoutToContent()
    }

    // ---------------------------------------------------------------- 内部

    private fun show(
        text: String,
        mood: PetMood,
        tint: Int?,
    ) {
        pendingDismiss?.let { removeCallbacks(it) }
        pendingDismiss = null
        bubble.text = text
        bubble.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        bubble.background = pill(tint)
        bubble.setTextColor(
            if (tint == null) {
                resolveColor(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)
            } else {
                blendOnSurface(tint)
            },
        )
        pet.setMood(mood)
        // 常驻显示：这里只按需重算高度，不再做展开/收起动画
        host?.visibility = View.VISIBLE
        visibility = View.VISIBLE
        relayoutToContent()
        onShownChanged?.invoke(true)
    }

    private fun onMood(mood: PetMood) {
        // 情绪由 show* 主动设定。宠物自己回到 idle 时不清气泡文字：
        // 文字的生灭由 show* / clearTextLater 管，否则刚写的句子会被立刻抹掉。
    }

    private fun pill(tint: Int?): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            if (tint == null) {
                setColor(
                    resolveColor(
                        com.google.android.material.R.attr.colorSurfaceContainerHigh,
                        0x33808080,
                    ),
                )
            } else {
                // 提示色做半透明底，不抢正文
                setColor((tint and 0x00FFFFFF) or 0x33000000)
            }
        }

    private fun blendOnSurface(tint: Int): Int {
        val onSurface = resolveColor(com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
        val dark = isDark()
        // 浅色主题配深字、深色主题配浅字，各掺一点提示色让语义还在
        val base = if (dark) Color.WHITE else onSurface
        return blend(base, tint, if (dark) 0.22f else 0.30f)
    }

    private fun blend(
        a: Int,
        b: Int,
        ratio: Float,
    ): Int {
        val r = (Color.red(a) * (1 - ratio) + Color.red(b) * ratio).toInt()
        val g = (Color.green(a) * (1 - ratio) + Color.green(b) * ratio).toInt()
        val bl = (Color.blue(a) * (1 - ratio) + Color.blue(b) * ratio).toInt()
        return Color.rgb(r, g, bl)
    }

    private fun isDark(): Boolean {
        val cfg = context.resources.configuration
        return (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolveColor(
        attr: Int,
        fallback: Int,
    ): Int {
        val tv = android.util.TypedValue()
        val ta = context.obtainStyledAttributes(tv.data, intArrayOf(attr))
        return try {
            if (ta.hasValue(0)) ta.getColor(0, fallback) else fallback
        } finally {
            ta.recycle()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 塞进容器时用。宠物条常驻，挂上即按内容高度展开可见。 */
    fun attachTo(
        parent: ViewGroup,
        index: Int = -1,
    ) {
        host = parent
        parent.visibility = View.VISIBLE
        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        if (index >= 0) parent.addView(this, index, lp) else parent.addView(this, lp)
    }
}
