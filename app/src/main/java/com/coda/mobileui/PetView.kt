package com.coda.mobileui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.coda.mobileui.core.ActorSnapshot
import com.coda.mobileui.core.GlyphDraw
import com.coda.mobileui.core.PetActor
import com.coda.mobileui.core.PetMood
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy
import com.coda.mobileui.core.SkinRequest
import com.coda.mobileui.core.PixelGrid
import kotlin.math.min

/** 挂载自愈的宽限时间：让 owner 在挂载后发起的解析先落地（OCR #922 medium）。 */
private const val SELF_HEAL_GRACE_MS = 500L

/**
 * 宠物渲染器。
 *
 * 严格按 critter 的绘制方式：地面是基准线，基框 18×10 的 row height 就是地面；
 * 姿态用像素包围盒绘制，所以抬手、垂腿这些超出基框的像素照样画得出来，不会被裁掉。
 *
 * 每 tick 由 PetActor 推进，渲染器只把 ActorSnapshot 画出来；快照相同就跳过重绘。
 * 没有常驻动画循环：只在下一个 tick 才 postDelayed 一次，页面不可见时停表。
 */
class PetView(
    context: Context,
) : View(context) {
    /**
     * 挂载自愈令牌：owner 一注入真实形象就作废，让挂起中的自愈结果作废（OCR #922 high）。
     * 与 PetBar/PetStageView 的 skinRequest 同思路，但作用域是「本视图的自愈」。
     */
    private val selfHeal = SkinRequest()

    /**
     * 当前皮肤。
     *
     * 初值刻意用 [PetSkins.placeholder] 而不是 PetSkins.resolve()（#922）：
     * 构造发生在主线程的布局路径上，而 resolve 会读皮肤目录、解析 JSON。
     * 占位皮肤与内置皮肤同为 18×10 网格，首帧布局不会跳；真实皮肤由
     * PetBar/PetStageView 通过 [PetSkins.resolveCooperatively] 在后台解析后注入。
     */
    var skin: PetSkin = PetSkins.placeholder
        set(value) {
            // 同一个实例直接短路（OCR #922 low）：先比引用再判 shouldApply，
            // 否则等值但不同实例的真实皮肤会绕过 field === value 清缓存、触发重渲染。
            if (field === value) return
            // 占位皮肤不覆盖已有的真实形象（OCR #922）：慢路径/解析失败时交付的是
            // 空调色板，直接套上去会让宠物凭空消失。判定规则统一在 PetSkinsThreadPolicy。
            if (!PetSkinsThreadPolicy.shouldApply(field, value)) return
            // 有真实形象落地就作废自愈令牌，避免挂起中的默认形象回填（OCR #922 high）。
            if (!PetSkinsThreadPolicy.isBlank(value)) selfHeal.invalidate()
            field = value
            gridCache.clear()
            bitmapCache.clear()
            colorCache.clear()
            actor = PetActor(value)
            actor.hidden = !isShown
            actor.reduceMotion = reduceMotion
            // 换皮肤时手指可能还按着（OCR low #829）：新 actor 不会继承按住状态，
            // 松手时那记 drop 会落在从没被拾起过的 actor 上。这里把模式补回去。
            if (holding) actor.setMode(value.interactions.held.takeIf { it.isNotEmpty() })
            lastSnapshot = null
            // current 还指着旧 actor/skin 的快照：不刷新的话，下面这次 invalidate
            // 会拿旧姿态配新皮肤画一帧，动画暂停时更会一直停在那帧上。
            current = actor.snapshot()
            requestLayout()
            invalidate()
        }

    var reduceMotion: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            actor.reduceMotion = value
            lastSnapshot = null
            invalidate()
        }

    /** 允许播放（页面不可见或滚动中可关掉，省电）。 */
    var animating: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (value) scheduleTick() else removeCallbacks(ticker)
        }

    /** 状态变化回调，方便外面同步文字。 */
    var onMoodChanged: ((PetMood) -> Unit)? = null

    private var actor = PetActor(skin)
    private val gridCache = HashMap<String, PixelGrid?>()
    private val bitmapCache = HashMap<String, android.graphics.Bitmap?>()

    /** 颜色串解析结果的缓存：粒子每帧、每个字形都要取色，不能每帧都 parseColor。 */
    private val colorCache = HashMap<String, Int>()
    private var lastSnapshot: ActorSnapshot? = null
    private var current: ActorSnapshot? = null

    private val ticker = Runnable { onTick() }

    /** 挂载自愈的延迟任务：留一个小窗口给 owner 的解析先落地，避免默认形象抢先显示（OCR #922）。 */
    private val selfHealRunnable = Runnable { runSelfHeal() }
    private val paint = Paint()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        shadowPaint.color = 0x47000000
        // 长按＝拎起来：进入 held 模式循环，松手播 drop 回到原状态。
        // 这是 setMode 这一层的真实触发点（#333）——皮肤本来就带 held/drop 片段，
        // 但此前没有任何交互调用它，那一层等于不存在。
        setOnLongClickListener {
            hold(true)
            true
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL,
                -> if (holding) hold(false)
            }
            // 返回 false：点击与长按仍交给控件自己的手势处理，不吞掉事件。
            false
        }
    }

    private var holding = false

    /** 拎起/放下。减少动态效果时不进 held 循环，也不播落地动画。 */
    private fun hold(up: Boolean) {
        if (holding == up) return
        holding = up
        if (reduceMotion) {
            actor.setMode(null)
            return
        }
        if (up) {
            actor.setMode(skin.interactions.held.takeIf { it.isNotEmpty() })
        } else {
            actor.setMode(null)
            skin.interactions.drop.takeIf { it.isNotEmpty() }?.let { actor.play(it) }
        }
        pump()
    }

    // ------------------------------------------------------------ 对外

    /** 切状态。 */
    fun setMood(
        mood: PetMood,
        animate: Boolean = true,
    ) {
        val before = actor.mood
        actor.setMood(mood, animate)
        if (before != actor.mood) onMoodChanged?.invoke(actor.mood)
        pump()
    }

    fun mood(): PetMood = actor.mood

    /** 换工作变体（laptop / think / read / bash / juggle）。 */
    fun setActivity(activity: String?) {
        actor.setActivity(activity)
        pump()
    }

    /** 点一下逗它。 */
    fun pet() {
        actor.pet()
        pump()
    }

    fun wake() {
        actor.wake()
        pump()
    }

    /** 立即推进一帧（状态刚变时不必等下一个 tick）。 */
    private fun pump() {
        if (animating) {
            lastSnapshot = null
            onTick()
        } else {
            // 暂停时 onTick 在推进前就返回，快照不会刷新：切情绪、拎起、
            // 逗一逗这些调用在暂停期间也必须立刻反映到画面上。
            current = actor.snapshot()
            lastSnapshot = current
            invalidate()
        }
    }

    // ------------------------------------------------------------ 时钟

    private fun onTick() {
        removeCallbacks(ticker)
        if (!animating) return
        actor.hidden = !isShown
        actor.step()
        current = actor.snapshot()
        if (current != lastSnapshot) {
            lastSnapshot = current
            invalidate()
        }
        scheduleTick()
    }

    private fun scheduleTick() {
        removeCallbacks(ticker)
        // hold(false) 会从 onDetachedFromWindow / onWindowVisibilityChanged 走到
        // pump() -> onTick() -> 这里；只判 animating 的话，脱离窗口或窗口不可见时
        // 仍会重新排上 ticker。窗口可见性另由 onWindowVisibilityChanged 负责。
        if (!animating || !isAttachedToWindow || !isShown) return
        postDelayed(ticker, skin.tickMs.toLong().coerceAtLeast(16))
    }

    // ------------------------------------------------------------ 绘制

    /** 一整格多少像素：基框宽度铺满控件宽度。 */
    private fun unit(): Float {
        val w = (width - paddingLeft - paddingRight).toFloat()
        if (w <= 0f) return 0f
        return w / skin.cols.coerceAtLeast(1)
    }

    override fun onDraw(canvas: Canvas) {
        val u = unit()
        if (u <= 0f) return
        val snap = current ?: return
        if (!snap.visible) return

        // 基框上方要留出两格（头顶挂件、抬手道具都在负 y），
        // onMeasure 预留的四格就是上下各两格，地面线必须把上面那两格算进来。
        val groundY = paddingTop + (skin.rows + 2) * u
        val baseLeft = paddingLeft + ((width - paddingLeft - paddingRight) - skin.cols * u) / 2f

        // 影子：贴在脚下，宽度随离地高度变化
        if (snap.shadowWidth > 0) {
            val sw = snap.shadowWidth * u
            val sh = min(2f * u, u * 0.5f).coerceAtLeast(2f)
            val cx = baseLeft + (skin.cols / 2f) * u
            rect.set(cx - sw / 2f, groundY - sh, cx + sw / 2f, groundY)
            canvas.drawRoundRect(rect, sh, sh, shadowPaint)
        }

        drawPose(canvas, snap, baseLeft, groundY, u)

        // 字形：道具 → 粒子 → 挂件 → 标记，都在身体之上，不裁切
        for (d in snap.props) drawGlyph(canvas, d, baseLeft, groundY, u)
        for (d in snap.particles) drawGlyph(canvas, d, baseLeft, groundY, u)
        snap.accessory?.let { drawGlyph(canvas, it, baseLeft, groundY, u) }
        snap.badge?.let { drawGlyph(canvas, it, baseLeft, groundY, u) }
    }

    /**
     * 画一个姿态。
     *
     * 基框坐标 y 向下、地面在第 rows 行；包围盒 minY 可能为负（画到地面以上更远），
     * 也可能超过 rows（垂下的腿）。位置按 (rows - minY - height) 反推。
     */
    private fun drawPose(
        canvas: Canvas,
        snap: ActorSnapshot,
        baseLeft: Float,
        groundY: Float,
        u: Float,
    ) {
        val grid = gridCache.getOrPut(snap.pose) { skin.gridOf(snap.pose) } ?: return
        val bmp = bitmapFor(grid, snap)
        val left = baseLeft + (snap.bodyX + grid.minX) * u
        val top = groundY + (snap.bodyY - grid.minY - grid.height) * u
        rect.set(left, top, left + grid.width * u, top + grid.height * u)
        paint.alpha = 255
        paint.isFilterBitmap = false
        canvas.drawBitmap(bmp, null, rect, paint)
    }

    /**
     * 一个姿态的一张位图。
     *
     * 缓存键带上淡化标记：原项目里 idle 与 error 会给整个状态加一层 dim，
     * 同姿态在两种状态下颜色不同，不能共用一个位图。
     */
    private fun bitmapFor(
        grid: PixelGrid,
        snap: ActorSnapshot,
    ): android.graphics.Bitmap {
        val key = snap.pose + if (snap.tintDim) "#dim" else ""
        bitmapCache[key]?.let { return it }
        val w = grid.width.coerceAtLeast(1)
        val h = grid.height.coerceAtLeast(1)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val line = grid.rows[y]
            for (x in 0 until w) {
                val ch = line[x]
                if (ch == '.') continue
                val hex = skin.palette[ch.toString()] ?: continue
                px[y * w + x] = skin.resolveColor(hex, snap.tintDim)
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        bitmapCache[key] = bmp
        return bmp
    }

    /** 画一个字形。x/y 是左上格，y 向下、地面在第 rows 行。 */
    private fun drawGlyph(
        canvas: Canvas,
        d: GlyphDraw,
        baseLeft: Float,
        groundY: Float,
        u: Float,
    ) {
        val rows = skin.glyph(d.glyph)
        if (rows.isEmpty()) return
        val w = rows.first().length
        val h = rows.size
        if (w <= 0) return
        // 颜色串固定来自皮肤/特效配置，逐帧 parseColor 太贵；结果按串缓存。
        val color =
            colorCache.getOrPut(d.color) {
                runCatching { android.graphics.Color.parseColor(d.color) }.getOrDefault(0xFFFFFFFF.toInt())
            }
        paint.color = color
        paint.alpha = (d.alpha.coerceIn(0.0, 1.0) * 255).toInt()
        val left = baseLeft + d.x * u
        val top = groundY + (d.y - skin.rows) * u
        for (r in 0 until h) {
            val line = rows[r]
            var c = 0
            while (c < line.length) {
                if (line[c] != '#') {
                    c++
                    continue
                }
                var end = c + 1
                while (end < line.length && line[end] == '#') end++
                rect.set(left + c * u, top + r * u, left + end * u, top + (r + 1) * u)
                canvas.drawRect(rect, paint)
                c = end
            }
        }
        paint.alpha = 255
    }

    /**
     * 挂载自愈：仍处于占位且 owner 没注入真实形象时，解析默认形象（OCR #922）。
     *
     * 宽限期只是把自愈推后，并不与 owner 的请求协同：Bg 队列饱和时 owner 的解析
     * 仍可能排在自愈之后，从而短暂闪过一次默认形象（最终状态仍正确）。这是已知
     * 取舍，换的是「调用方漏注入时宠物不会永远空着」（OCR #922 low）。
     */
    private fun runSelfHeal() {
        // owner 已经注入真实形象（skin 不再是占位）就不要再插一脚。
        if (!PetSkinsThreadPolicy.isBlank(skin)) return
        selfHeal.request(context, PetSkins.defaultId, current = { skin }) { resolved ->
            // 结果回来时视图可能已经 detach：写皮肤幂等、挂载后照常显示，
            // 因此不按 isAttachedToWindow 过滤；要防的是迟到的旧结果（令牌）。
            // 线程约定：只有主线程调 onAttachedToWindow 这条路径；SkinRequest
            // 的令牌读写与 isCancelled 闭包都假设只在主线程使用（OCR #922 low）。
            if (PetSkinsThreadPolicy.isBlank(skin)) skin = resolved
        }
    }

    // ------------------------------------------------------------ 生命周期

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 兜底自愈（#922）：构造时用的是占位皮肤，正常路径由 PetBar/PetStageView
        // 在后台解析后注入真实皮肤。万一有调用方忘了注入，这里补一次，
        // 避免宠物永远停在「什么都不画」的占位状态。
        //
        // 但挂载通常**早于** owner 的 applySkin/bind（OCR #922）：直接入队会和用户
        // 真正想要的形象抢同一个 Bg 队列。owner 的解析在 Bg 线程里跑，post 执行时
        // 它多半还没落地，`skin` 仍是占位——靠 skin 判断「有没有人已发起解析」是
        // 不成立的（OCR #922 high）。因此用「挂载这一代」的令牌：owner 一注入真实
        // 形象就把令牌作废，自愈的迟到结果直接丢弃，默认形象不会盖掉用户选的。
        // 每次挂载作废上一次的挂起自愈，避免旧结果回填。
        selfHeal.invalidate()
        if (PetSkinsThreadPolicy.isBlank(skin)) {
            // 延迟小窗口再自愈：挂载通常早于 owner 的 applySkin/bind，立刻入队会让默认
            // 形象先解析、先显示一瞬（OCR #922 medium）。
            postDelayed(selfHealRunnable, SELF_HEAL_GRACE_MS)
        }
        scheduleTick()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        bitmapCache.clear()
        colorCache.clear()
        // 触摸流可能没有 UP/CANCEL 就断（父容器拦截、窗口拆除，OCR #820）：
        // holding 卡 true 会让下次长按被幂等闸门吞掉，held 循环也停不下来。
        if (holding) hold(false)
        // hold(false) -> pump() -> onTick() 会在末尾再 scheduleTick 一次，
        // 所以真正脱离窗口后必须最后再取消一遍。
        removeCallbacks(ticker)
        // 作废在途的自愈请求（已提交的比未触发的更该撤）：迟到的默认形象不能
        // 写进已脱离的视图，回调闭包也不再扣住本视图（OCR #922 medium）。
        // 重新挂载时 onAttachedToWindow 会重新武装自愈，恢复不受影响。
        selfHeal.invalidate()
        // 未触发的自愈任务不能带着对视图的引用留在队列里（OCR #922 medium）。
        removeCallbacks(selfHealRunnable)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // 窗口整体不可见（Activity 停止）同样收不到 UP：拎着的状态就地放下。
        if (visibility != VISIBLE && holding) hold(false)
        // 窗口不可见时停表、重新可见时恢复：isShown 只看视图自身的可见链，
        // 挡不住「视图仍可见但窗口不可见」这一种情况。
        if (visibility == VISIBLE) scheduleTick() else removeCallbacks(ticker)
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            scheduleTick()
        } else {
            removeCallbacks(ticker)
        }
    }

    /** 高度按基框比例算：宽度定下来一格多大就定了，控件高度 = 基框 + 上下余量。 */
    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val cols = skin.cols.coerceAtLeast(1)
        val cell = (w - paddingLeft - paddingRight) / cols.toFloat()
        // 上下各留两格：头顶挂件要空间，脚下要影子
        val h = (cell * (skin.rows + 4)).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }
}
