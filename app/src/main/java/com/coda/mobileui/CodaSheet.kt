package com.coda.mobileui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Bg
import com.coda.mobileui.ui.BitmapBlur
import com.google.android.material.color.MaterialColors

/**
 * 标准半屏卡片容器：
 * - 常规模式：从底部升起，默认停靠为「悬浮卡片」（四周留距、四角圆角）；
 *   向上拖动展开为真全屏（无缝隙、四角直角、紧贴屏幕），向下拖回卡片，卡片态继续下拉关闭；
 * - 紧凑模式（compact）：高度随内容自适应（上限约 0.72 屏），仅支持下拉关闭；
 * - 顶部中央为滑动把手（无关闭按钮；关闭靠下拉、点遮罩或返回键）；
 * - 内容由调用方填充；确认类用「副按钮 + 主按钮」页脚，选择/表单类用 content 区域。
 */
class CodaSheet(
    private val activity: Activity,
) {
    companion object {
        /** 半屏卡片高度占屏高比例。 */
        private const val HALF_RATIO = 0.61f

        /** 紧凑模式内容区高度上限占屏高比例。 */
        private const val COMPACT_MAX_RATIO = 0.72f

        /** 卡片态四周留距。 */
        private const val CARD_GAP_DP = 16f

        /** 卡片圆角：取 dimen/corner_panel（#53 四档之一），不再写死 28f。 */
        private val CARD_CORNER_RES = R.dimen.corner_panel

        /**
         * 退出动画结束时是否还能去清理引用。
         *
         * 一次 dismiss 的动画要跑 Motion.STANDARD（240ms），这段时间里完全可能再 show 一次：
         * 旧回调若无条件把 root/panel 置空，清掉的是新卡片刚建好的引用，
         * 新弹窗从此既关不掉也 navigate 不了。用代际号把两者隔开。
         */
        internal fun shouldApplyDismiss(
            generatedAt: Long,
            current: Long,
        ): Boolean = generatedAt == current
    }

    private var titleText: String? = null
    private var subtitleText: String? = null
    private var headerActionText: String? = null
    private var headerActionBlock: ((CodaSheet) -> Unit)? = null
    private var primaryText: String? = null
    private var primaryBlock: ((CodaSheet) -> Unit)? = null
    private var secondaryText: String? = null
    private var secondaryBlock: ((CodaSheet) -> Unit)? = null
    private var contentBlock: ((LinearLayout) -> Unit)? = null
    private var liveContentCol: LinearLayout? = null
    private var onDismissBlock: (() -> Unit)? = null
    private var compactMode = false

    private var root: FrameLayout? = null
    private var scrim: View? = null

    /**
     * 遮罩背后的模糊快照（#1105）。
     *
     * 遮罩是同一窗口内的子 View，平台级「模糊窗口背后」的 API
     * （`FLAG_BLUR_BEHIND` / `setBackgroundBlurRadius`）只作用于窗口，
     * 对同窗口子 View 没有任何效果，所以这里走位图路线：
     * 打开时对内容区截一次图、降采样、后台模糊、放大绘制。
     */
    private var scrimImage: ImageView? = null

    /**
     * 本次展示是否还需要这张模糊图。
     *
     * 后台模糊跑完时卡片可能已经关了（甚至又开了一次新的），
     * 只有代际仍然匹配且本标志为真才允许把结果贴上去，否则直接回收，
     * 避免把上一次的快照贴到新卡片上。
     */
    private var blurWanted = false
    private var panel: LinearLayout? = null
    private var grabberRow: FrameLayout? = null
    private var footerRow: LinearLayout? = null

    /** 拖拽区（把手 + headerAction 行）；navigate 换页时重建其中的操作行。 */
    private var dragAreaRow: LinearLayout? = null
    private var backCallback: OnBackPressedCallback? = null
    private var panelAnim: ValueAnimator? = null
    private var fullScreenH = 0
    private var statusBarH = 0
    private var navBarH = 0

    /** 当前输入法高度；键盘弹起时整张卡片要抬到它上面。 */
    private var imeInset = 0
    private var cornerPx = 0f

    // 以下三个只在卡片显示期间有效：navigate() 重建内容与底栏时要用到。
    private var livePanel: LinearLayout? = null
    private var liveScroll: android.widget.ScrollView? = null
    private var liveColors: IntArray? = null

    /** 当前停靠进度：0 = 卡片态（半屏），1 = 全屏。换页后按它套回同样的高度与避让。 */
    private var dockProgress = 0f

    /** navigate() 的过渡进行中标记，防止连点导致两次换页叠加。 */
    private var navigating = false

    /** 每次 show/dismiss 递增；退出动画用它判断自己是否已经过期。 */
    private var generation = 0L

    /** 已关闭但动画未结束时又被 show 打断，那个回调仍要补一次。 */
    private var pendingDismissBlock: (() -> Unit)? = null

    var isShowing: Boolean = false
        private set

    fun title(text: String): CodaSheet = apply { titleText = text }

    fun subtitle(text: String): CodaSheet = apply { subtitleText = text }

    fun headerAction(
        text: String,
        block: (CodaSheet) -> Unit,
    ): CodaSheet =
        apply {
            headerActionText = text
            headerActionBlock = block
        }

    fun content(block: (LinearLayout) -> Unit): CodaSheet = apply { contentBlock = block }

    fun primaryAction(
        text: String,
        block: (CodaSheet) -> Unit,
    ): CodaSheet =
        apply {
            primaryText = text
            primaryBlock = block
        }

    /** 页脚次要按钮（与主按钮并排，描边样式）。 */
    fun secondaryAction(
        text: String,
        block: (CodaSheet) -> Unit,
    ): CodaSheet =
        apply {
            secondaryText = text
            secondaryBlock = block
        }

    /**
     * 注册关闭回调，**叠加而不是覆盖**（#749）。
     *
     * 同一个 sheet 可能被多方绑定：OAuthAccountsSheet 自己注册了
     * `closed = true; io.shutdownNow()`，而 attachTo 里的 bindAccountPage 又注册
     * `io.shutdown()`。原来的单回调赋值会让后者顶掉前者，于是 closed 永远不置位、
     * 列表的单线程执行器每次打开都泄漏一条线程，新加的 `if (closed)` 守卫全部失效。
     *
     * 按注册顺序依次执行；其中一个抛异常不影响其余清理。
     */
    fun onDismiss(block: () -> Unit): CodaSheet =
        apply {
            // 每个回调都要护异常，包括最新注册的这一个：它处于链尾，
            // 只包 prev 的话最后一个抛异常照样在主线程崩溃（OCR medium）。
            val guarded = {
                try {
                    block()
                } catch (e: Exception) {
                    AppLog
                        .w("CodaSheet", "dismiss 回调失败：${e.message}")
                }
            }
            val prev = onDismissBlock
            onDismissBlock =
                if (prev == null) {
                    guarded
                } else {
                    {
                        prev()
                        guarded()
                    }
                }
        }

    /** 紧凑模式：高度随内容自适应（上限约 0.72 屏），仅支持下拉关闭。 */
    fun compact(): CodaSheet = apply { compactMode = true }

    private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun color(
        attr: Int,
        fallback: Int,
    ): Int = PaletteColors.getColor(activity.window.decorView, attr, fallback)

    private fun cardHeightPx(): Int = (fullScreenH * HALF_RATIO).toInt()

    /**
     * 作废上一次尚未跑完的退出动画。
     *
     * 退出动画的结束回调会清空 root/panel 等引用；若这期间同一实例又 show 了一次，
     * 被清掉的就是新卡片的引用。这里先把旧视图从窗口摘掉，并补一次关闭回调，
     * 让调用方有机会复位自己的状态，然后旧动画的结束回调会因为代际不符而跳过。
     */
    private fun abandonClosingSheet() {
        val oldRoot = root ?: return
        panel?.animate()?.cancel()
        cancelPanelAnim()
        (oldRoot.parent as? ViewGroup)?.removeView(oldRoot)
        root = null
        scrim = null
        releaseScrimBlur()
        panel = null
        grabberRow = null
        footerRow = null
        dragAreaRow = null
        backCallback?.let {
            it.isEnabled = false
            it.remove()
        }
        backCallback = null
        livePanel = null
        liveScroll = null
        liveContentCol = null
        liveColors = null
        navigating = false
        val block = pendingDismissBlock
        pendingDismissBlock = null
        block?.invoke()
    }

    /** 显示半屏卡片（常规模式默认停靠卡片态；紧凑模式自适应内容高度）。 */
    fun show() {
        if (isShowing) return
        // dismiss 回调链跨 show 保留：调用方普遍是 `.onDismiss { … }.show()`
        // 的流式写法，回调注册在 show 之前、属于新生命周期，show 里清链
        // 会把它们全丢掉（OCR critical）。重复 show 同一实例时调用方会再注册
        // 一遍，链可能叠层——但清理回调（shutdown/removeCallbacks）幂等，
        // 叠层的代价远小于丢回调的泄漏。上一轮的在途关闭由 abandonClosingSheet
        // 派发旧链收尾。
        abandonClosingSheet()
        // 旧链的关闭回调里可能又调用了一次 show()（OCR high）：那次已经建好
        // 新卡片并把 isShowing 置回 true，这里必须收手，否则下面会再建一个
        // 根视图并覆盖 root/panel，第一个视图树泄漏、状态错乱。
        if (isShowing) return
        generation += 1
        // 每次 show 都是新的 rootView（零内边距）。上一轮留下的 imeInset 会让
        // insets 回调里的相等判断跳过补齐，键盘直接盖住内容（OCR high）。
        // 复位为 0，让新视图按当前实际高度重新应用。
        imeInset = 0
        val decor = activity.window.decorView as ViewGroup
        val screenH = activity.resources.displayMetrics.heightPixels
        statusBarH = statusBarHeightPx()
        navBarH = navBarHeightPx()
        fullScreenH = if (decor.height > 0) decor.height else screenH + statusBarH

        val surface = color(com.google.android.material.R.attr.colorSurface, Color.WHITE)
        val onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
        val onSurfaceVariant =
            color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)
        val primary = color(androidx.appcompat.R.attr.colorPrimary, onSurface)
        val onPrimary = color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)

        val rootView = FrameLayout(activity)

        // 遮罩：点击关闭。
        //
        // 用 ImageView 而不是纯色 View：底图是「打开瞬间的背景快照」（模糊后贴上来），
        // 底色始终保留半透明黑——模糊还没算好、算失败、或根本截不到图时，
        // 看到的就是改造前的 0x88000000 压黑，不会白屏也不会跳变。
        val scrimView =
            ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setBackgroundColor(BitmapBlur.FALLBACK_DIM)
                alpha = 0f
                setOnClickListener { dismiss() }
            }
        rootView.addView(scrimView, matchParams())
        // 先登记引用再截图：后台模糊可能很快回来，贴图时要用到它。
        scrimImage = scrimView
        // 背景模糊默认关闭（#1105）：只有用户在「外观」里打开才截快照。
        // 关着时不截一张图、不占后台线程，遮罩就是原来的 0x88000000 纯色。
        blurWanted = SettingsStore.get(activity).blurSheetScrim
        if (blurWanted) {
            // 快照必须在 rootView 挂上 decor 之前拍：否则拍到的就是卡片自己。
            captureScrimBlur(decor)
        }

        // 面板（卡片态：四周留距 + 四角圆角；全屏态：无距、无圆角、贴满屏幕）
        cornerPx = activity.resources.getDimension(CARD_CORNER_RES)
        val panelView =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background =
                    GradientDrawable().apply {
                        setColor(surface)
                        cornerRadii =
                            floatArrayOf(
                                cornerPx,
                                cornerPx,
                                cornerPx,
                                cornerPx,
                                cornerPx,
                                cornerPx,
                                cornerPx,
                                cornerPx,
                            )
                    }
                elevation = dp(24f).toFloat()
                outlineProvider =
                    object : ViewOutlineProvider() {
                        override fun getOutline(
                            view: View,
                            outline: Outline,
                        ) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                        }
                    }
            }
        val panelParams =
            if (compactMode) {
                FrameLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM,
                    ).apply {
                        leftMargin = dp(CARD_GAP_DP)
                        rightMargin = dp(CARD_GAP_DP)
                        bottomMargin = dp(CARD_GAP_DP)
                    }
            } else {
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    cardHeightPx(),
                    Gravity.BOTTOM,
                )
            }
        rootView.addView(panelView, panelParams)

        // 拖拽区：滑动把手行（+ 可选操作行）
        val dragArea = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        dragAreaRow = dragArea
        val grabRow =
            FrameLayout(activity).apply {
                addView(
                    View(activity).apply {
                        background =
                            GradientDrawable().apply {
                                cornerRadius = dp(2f).toFloat()
                                setColor(withAlpha(onSurface, 0.35f))
                            }
                    },
                    FrameLayout.LayoutParams(dp(36f), dp(4f), Gravity.CENTER),
                )
            }
        grabberRow = grabRow
        dragArea.addView(
            grabRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(20f)),
        )

        rebuildHeaderAction(onSurface)
        panelView.addView(
            dragArea,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 内容滚动区
        val contentCol =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(insetH(), dp(8f), insetH(), dp(20f))
            }
        liveContentCol = contentCol
        val scroll: ScrollView =
            if (compactMode) {
                MaxHeightScrollView(activity).apply {
                    maxHeightPx = (screenH * COMPACT_MAX_RATIO).toInt()
                }
            } else {
                ScrollView(activity)
            }
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_ALWAYS
        // 记下容器与配色，供 navigate() 在同一张卡片里重建内容
        livePanel = panelView
        liveScroll = scroll
        liveColors = intArrayOf(onSurface, onSurfaceVariant, primary, onPrimary)
        scroll.addView(
            contentCol,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        panelView.addView(
            scroll,
            if (compactMode) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            },
        )

        val titles = addTitleAndSubtitle(contentCol, onSurface, onSurfaceVariant)
        contentBlock?.invoke(contentCol)
        alignSheetTitleWithSettingsList(contentCol, titles)

        // 页脚按钮（可选：单主按钮，或 副+主 双按钮）
        if (primaryText != null || secondaryText != null) {
            val footer =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(insetH(), dp(10f), insetH(), dp(24f))
                }

            fun footerButton(
                label: String,
                filled: Boolean,
                block: (CodaSheet) -> Unit,
            ): TextView =
                TextView(activity).apply {
                    text = label
                    textSize = 15f
                    gravity = Gravity.CENTER
                    if (filled) {
                        setTextColor(onPrimary)
                        background =
                            GradientDrawable().apply {
                                cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                                setColor(primary)
                            }
                    } else {
                        setTextColor(onSurface)
                        background =
                            GradientDrawable().apply {
                                cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                                setStroke(dp(1f), withAlpha(onSurface, 0.25f))
                            }
                    }
                    setOnClickListener { block(this@CodaSheet) }
                }
            val both = primaryText != null && secondaryText != null
            if (secondaryText != null) {
                footer.addView(
                    footerButton(secondaryText!!, false) { secondaryBlock?.invoke(it) },
                    LinearLayout.LayoutParams(0, dp(52f), 1f).apply {
                        if (both) rightMargin = dp(12f)
                    },
                )
            }
            if (primaryText != null) {
                footer.addView(
                    footerButton(primaryText!!, true) { primaryBlock?.invoke(it) },
                    LinearLayout.LayoutParams(0, dp(52f), 1f),
                )
            }
            footerRow = footer
            panelView.addView(
                footer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        // —— 拖拽逻辑 ——
        val fling = ViewConfiguration.get(activity).scaledMinimumFlingVelocity.toFloat()
        var dragging = false
        var startRawY = 0f
        var startTrans = 0f
        var startH = 0
        var lastH = 0
        var lastRawY = 0f
        var lastMoveAt = 0L
        dragArea.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    startRawY = ev.rawY
                    startTrans = panelView.translationY
                    startH = panelView.height
                    lastH = startH
                    lastRawY = ev.rawY
                    lastMoveAt = SystemClock.uptimeMillis()
                    cancelPanelAnim()
                    panelView.animate().cancel()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dy = ev.rawY - startRawY
                    if (compactMode) {
                        // 紧凑模式：仅向下拖（关），向上阻尼
                        var t = startTrans + dy
                        if (t < 0f) t = t * 0.3f
                        panelView.translationY = t
                    } else {
                        // 常规模式：直接调整高度（上拖变大、下拖变小），越界阻尼
                        var h = startH - dy.toInt()
                        if (h > fullScreenH) h = fullScreenH + ((h - fullScreenH) * 0.35f).toInt()
                        val minH = (cardHeightPx() * 0.42f).toInt()
                        if (h < minH) h = minH
                        applyDock(
                            (h - cardHeightPx()).toFloat() / (fullScreenH - cardHeightPx()),
                            h,
                        )
                        lastH = h
                    }
                    lastRawY = ev.rawY
                    lastMoveAt = SystemClock.uptimeMillis()
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    val now = SystemClock.uptimeMillis()
                    val dt = (now - lastMoveAt).coerceAtLeast(1L)
                    val vy = (ev.rawY - lastRawY) / dt.toFloat() * 1000f
                    val flingDown = vy > fling * 1.1f
                    val flingUp = vy < -fling * 1.1f
                    if (compactMode) {
                        val t = panelView.translationY
                        if (t > dp(80f) || (t > dp(16f) && flingDown)) dismiss() else animateCompactBack()
                    } else {
                        val h = lastH
                        val belowCard = cardHeightPx() - h
                        val span = (fullScreenH - cardHeightPx()).toFloat()
                        when {
                            belowCard > dp(110f) || (belowCard > dp(24f) && flingDown) -> dismiss()
                            flingUp && h > cardHeightPx() + dp(24f) -> snapTo(1f, h)
                            flingDown && h < fullScreenH - dp(40f) -> snapTo(0f, h)
                            h > cardHeightPx() + span * 0.5f -> snapTo(1f, h)
                            else -> snapTo(0f, h)
                        }
                    }
                    true
                }

                else -> {
                    false
                }
            }
        }

        // 返回键优先关闭
        if (activity is ComponentActivity) {
            val cb =
                object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() {
                        dismiss()
                    }
                }
            backCallback = cb
            (activity as ComponentActivity).onBackPressedDispatcher.addCallback(activity as ComponentActivity, cb)
        }

        decor.addView(rootView, matchParams())
        root = rootView
        // 应用是 edge-to-edge，Android 11 起 adjustResize 不再缩小窗口：
        // 不自己处理 ime inset，键盘会直接盖住输入框与底部按钮。
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val ime =
                insets
                    .getInsets(
                        androidx.core.view.WindowInsetsCompat.Type
                            .ime(),
                    ).bottom
            if (ime != imeInset) {
                imeInset = ime
                view.setPadding(0, 0, 0, ime)
            }
            insets
        }
        scrim = scrimView
        panel = panelView
        isShowing = true

        // 初始形态与入场动画
        if (!compactMode) {
            applyDock(0f)
            panelView.translationY = (cardHeightPx() + dp(CARD_GAP_DP)).toFloat()
            panelView
                .animate()
                .translationY(0f)
                .setDuration(Motion.EMPHASIZED)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        } else {
            panelView.post {
                val slide = (panelView.height + dp(CARD_GAP_DP)).toFloat()
                panelView.translationY = slide
                panelView
                    .animate()
                    .translationY(0f)
                    .setDuration(Motion.EMPHASIZED)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                    .start()
            }
        }
        scrimView
            .animate()
            .alpha(1f)
            .setDuration(Motion.STANDARD)
            .start()
    }

    /**
     * 应用停靠进度：p=0 卡片态（半屏），p=1 全屏态。
     * 调整高度 / 四周留距 / 圆角 / 顶部内边距（状态栏避让）与阴影。
     */
    private fun applyDock(
        pRaw: Float,
        heightOverride: Int? = null,
    ) {
        val panelView = panel ?: return
        val p = pRaw.coerceIn(0f, 1f)
        dockProgress = p
        val full = fullScreenH
        val card = cardHeightPx()
        val h = heightOverride ?: (card + ((full - card) * p).toInt())
        val gap = (dp(CARD_GAP_DP) * (1f - p)).toInt()
        val lp = panelView.layoutParams as FrameLayout.LayoutParams
        if (lp.height != h || lp.leftMargin != gap || lp.rightMargin != gap || lp.bottomMargin != gap) {
            lp.height = h
            lp.leftMargin = gap
            lp.rightMargin = gap
            lp.bottomMargin = gap
            panelView.layoutParams = lp
        }
        val radius = activity.resources.getDimension(CARD_CORNER_RES) * (1f - p)
        (panelView.background as? GradientDrawable)?.let { bg ->
            bg.cornerRadii =
                floatArrayOf(
                    radius,
                    radius,
                    radius,
                    radius,
                    radius,
                    radius,
                    radius,
                    radius,
                )
        }
        cornerPx = radius
        panelView.invalidateOutline()
        panelView.elevation = dp(24f) * (1f - p)
        // 全屏态：把手等交互组件避让顶部状态栏/挖孔（对齐主界面控制栏的避让口径）
        val topPad = ((safeTopInsetPx + dp(4f)) * p).toInt()
        (grabberRow?.layoutParams as? LinearLayout.LayoutParams)?.let { glp ->
            val gh = dp(20f) + topPad
            if (glp.height != gh) {
                glp.height = gh
                grabberRow?.layoutParams = glp
            }
        }
        grabberRow?.setPadding(0, topPad, 0, 0)
        // 横向内边距与标题/正文同源（insetH，16dp），写死旧值会在 show 后立即错位。
        footerRow?.setPadding(insetH(), dp(10f), insetH(), dp(24f) + (navBarH * p).toInt())
    }

    /** 拖拽松手后吸附到卡片（p=0）或全屏（p=1）。 */
    private fun snapTo(
        p: Float,
        fromH: Int? = null,
    ) {
        val panelView = panel ?: return
        cancelPanelAnim()
        val full = fullScreenH
        val card = cardHeightPx()
        val h0 = fromH ?: panelView.height
        val h1 = card + ((full - card) * p).toInt()
        val p0 = ((h0 - card).toFloat() / (full - card)).coerceIn(0f, 1f)
        val anim =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = Motion.STANDARD
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    applyDock(p0 + (p - p0) * t, (h0 + ((h1 - h0) * t)).toInt())
                }
                start()
            }
        panelAnim = anim
    }

    /** 紧凑模式：下拉未达关闭阈值时弹回。 */
    private fun animateCompactBack() {
        val p = panel ?: return
        p.animate().cancel()
        p
            .animate()
            .translationY(0f)
            .setDuration(Motion.STANDARD)
            .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
            .start()
    }

    private fun cancelPanelAnim() {
        panelAnim?.cancel()
        panelAnim = null
    }

    /** 展示后更新内容（清空并重建；供异步加载完成后刷新用）。 */
    fun refreshContent(block: (LinearLayout) -> Unit) {
        contentBlock = block
        val col = liveContentCol ?: return
        col.removeAllViews()
        block(col)
        // 底部按钮也一并按当前字段重建：调用方可能在内容就位后才补 primaryAction/
        // secondaryAction（如克隆完成后再给"打开工作区"），只清内容不重建按钮，
        // 按钮永远不会出现。按钮全空时移除旧底栏。
        rebuildFooter()
        // 头部操作行也要重建（OCR low #830）：调用方可能在内容就位后才补 headerAction，
        // 只重建底栏会让表头停在旧状态，直到下次 navigate() 才出现（#649 同类问题）。
        liveColors?.get(0)?.let { rebuildHeaderAction(it) }
    }

    /** 按当前 primary/secondary 字段重建底栏；卡片未显示或无按钮时移除旧底栏。 */
    private fun rebuildFooter() {
        val panelView = livePanel ?: return
        val contentCol = liveContentCol ?: return
        val colors = liveColors ?: return
        footerRow?.let { panelView.removeView(it) }
        footerRow = null
        if (primaryText == null && secondaryText == null) return
        val onSurface = colors[0]
        val primary = colors[2]
        val onPrimary = colors[3]
        val footer =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(insetH(), dp(10f), insetH(), dp(24f))
            }

        fun footerButton(
            label: String,
            filled: Boolean,
            block: (CodaSheet) -> Unit,
        ): TextView =
            TextView(activity).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                if (filled) {
                    setTextColor(onPrimary)
                    background =
                        GradientDrawable().apply {
                            cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                            setColor(primary)
                        }
                } else {
                    setTextColor(onSurface)
                    background =
                        GradientDrawable().apply {
                            cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                            setStroke(dp(1f), withAlpha(onSurface, 0.25f))
                        }
                }
                setOnClickListener { block(this@CodaSheet) }
            }
        val both = primaryText != null && secondaryText != null
        if (secondaryText != null) {
            footer.addView(
                footerButton(secondaryText!!, false) { secondaryBlock?.invoke(it) },
                LinearLayout.LayoutParams(0, dp(52f), 1f).apply {
                    if (both) rightMargin = dp(12f)
                },
            )
        }
        if (primaryText != null) {
            footer.addView(
                footerButton(primaryText!!, true) { primaryBlock?.invoke(it) },
                LinearLayout.LayoutParams(0, dp(52f), 1f),
            )
        }
        footerRow = footer
        panelView.addView(
            footer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        // 重建后的 footer 只有基础内边距：把当前停靠进度套回去，
        // 否则全屏态刷新内容后导航栏避让丢失，底栏被导航栏压住。
        if (!compactMode) applyDock(dockProgress, panelView.height.takeIf { it > 0 })
        contentCol.requestLayout()
    }

    /** 标题/副标题视图（可能为 null）；返回给设置列表对齐逻辑调整水平内边距。 */
    private fun addTitleAndSubtitle(
        contentCol: LinearLayout,
        onSurface: Int,
        onSurfaceVariant: Int,
    ): Pair<TextView?, TextView?> {
        var titleView: TextView? = null
        var subtitleView: TextView? = null
        if (!titleText.isNullOrEmpty()) {
            titleView =
                TextView(activity).apply {
                    text = titleText
                    textSize = 22f
                    setTextColor(onSurface)
                    typeface =
                        android.graphics.Typeface.create(
                            "sans-serif-medium",
                            android.graphics.Typeface.NORMAL,
                        )
                }
            contentCol.addView(titleView)
        }
        if (!subtitleText.isNullOrEmpty()) {
            subtitleView =
                TextView(activity).apply {
                    text = subtitleText
                    textSize = 14f
                    setTextColor(onSurfaceVariant)
                    setPadding(0, dp(6f), 0, dp(2f))
                }
            contentCol.addView(subtitleView)
        }
        return titleView to subtitleView
    }

    /**
     * 内容里嵌了 [SettingsViewBuilder] 渲染的设置卡片时，把标题/副标题缩进到
     * 卡片文字同一条竖线：卡片文字 = 内容区 content_padding_h(16) + 卡片文字缩进
     * （sheet 内嵌时 cardInset=0，即 settings_card_text_inset 16）= 32dp（相对面板）。
     * 缩进量直接读 SettingsViewBuilder 写进 `coda_settings_list` tag 的实际值
     * （cardInset + cardTextInset），不假设宿主传了 horizontalInsetPx = 0。
     * 没有设置卡片的 sheet 内容不缩进，标题保持 16dp。
     */
    private fun alignSheetTitleWithSettingsList(
        contentCol: LinearLayout,
        titles: Pair<TextView?, TextView?>,
    ) {
        val settingsInset = findSettingsListTextInset(contentCol) ?: return
        // 内容列左缘已有 content_padding_h，标题 Padding 再加卡片文字缩进即为同线。
        titles.first?.let { title ->
            title.setPadding(settingsInset, title.paddingTop, 0, title.paddingBottom)
        }
        titles.second?.let { subtitle ->
            subtitle.setPadding(settingsInset, subtitle.paddingTop, 0, subtitle.paddingBottom)
        }
    }

    /** 递归查找第一个带 coda_settings_list tag 的容器并返回其卡片文字缩进（px）。 */
    private fun findSettingsListTextInset(view: View): Int? {
        (view.getTag(R.id.coda_settings_list) as? Int)?.let { return it }
        if (view !is ViewGroup) return null
        for (i in 0 until view.childCount) {
            findSettingsListTextInset(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    /**
     * 按当前 headerAction 字段重建操作行：新页定义了才显示，没定义就移除。
     * navigate 换页只重建内容区时，旧操作行会残留（点了触发旧逻辑），
     * 新页的操作行则永远不出现——这里统一收口。
     */
    private fun rebuildHeaderAction(onSurface: Int) {
        val dragArea = dragAreaRow ?: return
        // 移除旧操作行（把手行是第 0 个子 View，保留）
        while (dragArea.childCount > 1) dragArea.removeViewAt(dragArea.childCount - 1)
        val label = headerActionText ?: return
        val header =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(insetH(), dp(6f), insetH(), dp(4f))
            }
        header.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(
            TextView(activity).apply {
                text = label
                textSize = 14f
                setTextColor(onSurface)
                background =
                    GradientDrawable().apply {
                        cornerRadius = activity.resources.getDimension(R.dimen.corner_bubble)
                        setStroke(dp(1f), withAlpha(onSurface, 0.25f))
                    }
                setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
                setOnClickListener { headerActionBlock?.invoke(this@CodaSheet) }
            },
        )
        dragArea.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun rebuildPage() {
        val panelView = livePanel ?: return
        val contentCol = liveContentCol ?: return
        val colors = liveColors ?: return
        val onSurface = colors[0]
        // 换页时操作行跟着新页定义重建（#649）。
        rebuildHeaderAction(onSurface)
        val onSurfaceVariant = colors[1]
        val primary = colors[2]
        val onPrimary = colors[3]

        // 旧的底栏整块移除，新页重建（没有按钮时就不加）
        footerRow?.let { panelView.removeView(it) }
        footerRow = null

        contentCol.removeAllViews()
        contentCol.setTag(R.id.coda_settings_list, null)
        val titles = addTitleAndSubtitle(contentCol, onSurface, onSurfaceVariant)
        contentBlock?.invoke(contentCol)
        alignSheetTitleWithSettingsList(contentCol, titles)

        if (primaryText != null || secondaryText != null) {
            val footer =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(insetH(), dp(10f), insetH(), dp(24f))
                }

            fun footerButton(
                label: String,
                filled: Boolean,
                block: (CodaSheet) -> Unit,
            ): TextView =
                TextView(activity).apply {
                    text = label
                    textSize = 15f
                    gravity = Gravity.CENTER
                    if (filled) {
                        setTextColor(onPrimary)
                        background =
                            GradientDrawable().apply {
                                cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                                setColor(primary)
                            }
                    } else {
                        setTextColor(onSurface)
                        background =
                            GradientDrawable().apply {
                                cornerRadius = activity.resources.getDimension(R.dimen.corner_panel)
                                setStroke(dp(1f), withAlpha(onSurface, 0.25f))
                            }
                    }
                    setOnClickListener { block(this@CodaSheet) }
                }
            val both = primaryText != null && secondaryText != null
            if (secondaryText != null) {
                footer.addView(
                    footerButton(secondaryText!!, false) { secondaryBlock?.invoke(it) },
                    LinearLayout.LayoutParams(0, dp(52f), 1f).apply {
                        if (both) rightMargin = dp(12f)
                    },
                )
            }
            if (primaryText != null) {
                footer.addView(
                    footerButton(primaryText!!, true) { primaryBlock?.invoke(it) },
                    LinearLayout.LayoutParams(0, dp(52f), 1f),
                )
            }
            footerRow = footer
            panelView.addView(
                footer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        contentCol.requestLayout()
        // 紧凑模式：卡片高度由内容自适应（WRAP_CONTENT），走 applyDock 会被改成固定半屏，
        // 换个页卡片高度就跳变。这里只刷新底栏的内边距，不动高度。
        if (compactMode) {
            footerRow?.setPadding(insetH(), dp(10f), insetH(), dp(24f))
            return
        }
        // 底栏内边距不能在这里写死：applyDock 会按停靠状态叠加导航栏避让（全屏态才加），
        // 这里如果设成基础值，全屏时底栏又会被导航栏压住。
        // 用一个成员记住当前停靠进度，换页后原样套回去，高度与内边距都保持一致。
        applyDock(dockProgress, panelView.height.takeIf { it > 0 })
    }

    /**
     * 在同一个卡片里换到下一页，不关闭卡片。
     *
     * 很多按钮的行为本来是"关掉当前卡片 → 打开另一张卡片"，观感上卡片要先沉下去再升起来，
     * 中间还有一段空白。这个方法保留卡片容器，只把标题、内容与底部按钮整块换掉，
     * 并做一次淡出 + 轻微位移的交叉过渡，看起来就是同一张卡片换了内容。
     *
     * 用法：在按钮回调里把原本"dismiss 后再 new CodaSheet(...).show()"的那段，
     * 改成 sheet.navigate { 在这里描述新一页 }。
     */
    fun navigate(block: CodaSheet.() -> Unit) {
        // 关闭动画期间 liveContentCol 还在、代际也已经翻到关闭那一代，
        // 此时换页会把内容重建到正在下沉的卡片上（OCR medium）。
        if (!isShowing) return
        val col = liveContentCol ?: return
        // 过渡期间再来一次会叠加两个 postDelayed，内容次序会乱，直接忽略。
        if (navigating) return
        navigating = true
        val myGen = generation
        // 先记下当前页描述：新页若什么都没定义，要原样填回去
        val old =
            PageSnapshot(
                title = titleText,
                subtitle = subtitleText,
                headerActionText = headerActionText,
                headerActionBlock = headerActionBlock,
                primaryText = primaryText,
                primaryBlock = primaryBlock,
                secondaryText = secondaryText,
                secondaryBlock = secondaryBlock,
                contentBlock = contentBlock,
            )

        // 关掉旧页：内容区与底部按钮一起淡出并轻微左移。
        // 这里原来漏了 start()，内容区其实从未淡出，只有底栏在动。
        val fadeOut = Motion.STANDARD
        col
            .animate()
            .alpha(0f)
            .translationX(-dp(12f).toFloat())
            .setDuration(fadeOut)
            .start()
        footerRow
            ?.animate()
            ?.alpha(0f)
            ?.setDuration(fadeOut)
            ?.start()

        col.postDelayed({
            // 卡片已被关掉，或同一实例又换了一代：这次过渡没有接收者了。
            // 过期 runnable 不得动 navigating（OCR #822）：它可能属于新一代
            // 在途过渡，清掉会击穿连点守卫。
            if (!shouldApplyDismiss(myGen, generation)) {
                return@postDelayed
            }
            if (!col.isAttachedToWindow) {
                // 同一代内视图已脱离窗口（如外层把整棵树摘掉）：没有接收者，
                // 但这条过渡的旗标必须放开，否则 navigating 永远为 true，
                // 之后再也换不了页（OCR medium）。
                navigating = false
                return@postDelayed
            }
            try {
                applyNextPage(col, old, block)
            } finally {
                // 重建中途抛异常也要放开限制
                navigating = false
            }
        }, fadeOut + 10)
    }

    /** navigate() 过渡开始前那一页的描述，新页为空时用它原样填回。 */
    private data class PageSnapshot(
        val title: String?,
        val subtitle: String?,
        val headerActionText: String?,
        val headerActionBlock: ((CodaSheet) -> Unit)?,
        val primaryText: String?,
        val primaryBlock: ((CodaSheet) -> Unit)?,
        val secondaryText: String?,
        val secondaryBlock: ((CodaSheet) -> Unit)?,
        val contentBlock: ((LinearLayout) -> Unit)?,
    )

    /** 把已淡出的卡片重建成新一页，并播放入场。 */
    private fun applyNextPage(
        col: LinearLayout,
        old: PageSnapshot,
        block: CodaSheet.() -> Unit,
    ) {
        // 复位动画状态
        col.animate().cancel()
        col.alpha = 1f
        col.translationX = 0f
        // 重置为一页干净的描述，再让调用方填新页
        titleText = null
        subtitleText = null
        headerActionText = null
        headerActionBlock = null
        primaryText = null
        primaryBlock = null
        secondaryText = null
        secondaryBlock = null
        contentBlock = null
        // 注意：dismiss 回调**不**随翻页清空（OCR 复审 high）。
        // OAuthSheet.show 只注册一次 teardown，之后每步 navigate 都不再注册；
        // 按页清会让第一次「继续」之后关卡片不再 teardown，轮询/WebView 全泄漏。
        // 回调是卡片级清理；重复叠加由 show() 的清空兜住。
        // 在同一个实例上应用新一页
        block()

        // 先判断这一页是不是真的定义了内容。判断必须放在动画之前：
        // 否则会先给空页播一遍淡入，再回滚，屏幕上会闪一下。
        val pageDefined =
            titleText != null || subtitleText != null ||
                headerActionText != null || contentBlock != null ||
                primaryText != null || secondaryText != null
        if (!pageDefined) {
            // 调用方没定义任何东西：把旧页原样填回去，卡片保持不可用状态而不是空白
            titleText = old.title
            subtitleText = old.subtitle
            headerActionText = old.headerActionText
            headerActionBlock = old.headerActionBlock
            primaryText = old.primaryText
            primaryBlock = old.primaryBlock
            secondaryText = old.secondaryText
            secondaryBlock = old.secondaryBlock
            contentBlock = old.contentBlock
        }

        // 重建这一页：标题 + 内容 + 底部按钮
        rebuildPage()

        // 新页从右侧轻轻推入（内容区与底栏一起）
        col.alpha = 0f
        col.translationX = dp(16f).toFloat()
        col
            .animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(Motion.QUICK)
            .start()
        footerRow?.let {
            it.alpha = 0f
            it
                .animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(Motion.QUICK)
                .start()
        }
    }

    /** 关闭半屏卡片（播放退出动画后移除）。 */
    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        // 记下这次关闭的代际与回调：动画跑完前可能又 show 一次，
        // 那时清理与回调都由 show 侧的 abandonClosingSheet 负责
        val myGen = ++generation
        pendingDismissBlock = onDismissBlock
        cancelPanelAnim()
        val rootView = root
        if (rootView == null) {
            // 没有视图可关也要派发回调（OCR #822）：权限/输入对话框靠
            // onDismiss 复位 responded/pending，静默丢链会让调用方永久
            // 以为卡片还开着。
            val block = pendingDismissBlock
            pendingDismissBlock = null
            runCatching { block?.invoke() }
            return
        }
        val scrimView = scrim
        val panelView = panel
        backCallback?.let {
            it.isEnabled = false
            it.remove()
        }
        backCallback = null
        panelView?.animate()?.cancel()
        val exit = ((panelView?.height ?: 0) + dp(CARD_GAP_DP)).toFloat()
        // 收尾只跑一次：正常结束与被取消都要清引用、派发回调（#752）。
        // withEndAction 只在正常结束时执行，动画被 cancel（拖动打断、
        // 视图 detach）时清理被跳过，视图树与回调全泄漏。
        var exitApplied = false
        var detachHook: android.view.View.OnAttachStateChangeListener? = null
        fun finishExit() {
            if (exitApplied) return
            exitApplied = true
            detachHook?.let { rootView.removeOnAttachStateChangeListener(it) }
            detachHook = null
            if (!shouldApplyDismiss(myGen, generation)) return
            (rootView.parent as? ViewGroup)?.removeView(rootView)
            root = null
            scrim = null
            // 关闭即释放快照：位图留在内存里既占几百 KB，又会让实例被复用后
            // 短暂贴出上一次的背景。
            releaseScrimBlur()
            panel = null
            grabberRow = null
            footerRow = null
            // dragAreaRow 也持有 Activity 视图树（OCR #822）：不清会让
            // rebuildHeaderAction 在已 dismiss 的实例上改僵尸视图。
            dragAreaRow = null
            // 这些引用指向已从窗口移除的视图：不清掉会一直持有整棵视图树，
            // 而且同一个 CodaSheet 实例被复用时 navigate 会操作僵尸视图。
            livePanel = null
            liveScroll = null
            liveContentCol = null
            liveColors = null
            navigating = false
            val block = pendingDismissBlock
            pendingDismissBlock = null
            block?.invoke()
        }
        // detach 兜底：View.dispatchDetachedFromWindow 走 cancelAnimatingView，
        // 内部 cancel 不派发 onAnimationCancel/End，上面的监听器收不到任何回调。
        // 挂 attach 状态监听补一次 finishExit（exitApplied 保证幂等）。
        val hook =
            object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) {}
                override fun onViewDetachedFromWindow(v: android.view.View) {
                    finishExit()
                }
            }
        detachHook = hook
        rootView.addOnAttachStateChangeListener(hook)
        // 已经脱离窗口的视图不会再有 detach 事件（OCR r9 medium）：动画只会
        // 排进 HandlerActionQueue 等下次 attach，finishExit 永远不跑，
        // pendingDismissBlock 里的 cancel/executor 清理全部漏掉。直接收尾。
        if (!rootView.isAttachedToWindow) {
            finishExit()
            return
        }
        panelView
            ?.animate()
            ?.translationY(exit)
            ?.setDuration(Motion.STANDARD)
            ?.setListener(
                object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        // 只在 end 清监听器：ViewPropertyAnimator 的 cancel 路径
                        // 派发完 onAnimationCancel 后会重读 mListener 调 onAnimationEnd，
                        // 在 cancel 里置 null 会让平台读到空引用（OCR r7 high）。
                        panelView.animate().setListener(null)
                        finishExit()
                    }
                    override fun onAnimationCancel(animation: android.animation.Animator) {
                        finishExit()
                    }
                },
            )?.start()
        scrimView
            ?.animate()
            ?.alpha(0f)
            ?.setDuration(Motion.QUICK)
            ?.start()
    }

    /** 顶部安全避让：状态栏与挖孔取较大值（对齐主界面 topSafeInset 口径）。 */
    private val safeTopInsetPx: Int by lazy {
        var cut = 0
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            cut = activity.window.decorView.rootWindowInsets
                ?.displayCutout
                ?.safeInsetTop ?: 0
        }
        maxOf(statusBarHeightPx(), cut)
    }

    private fun statusBarHeightPx(): Int =
        try {
            val id = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) activity.resources.getDimensionPixelSize(id) else dp(24f)
        } catch (_: Throwable) {
            dp(24f)
        }

    /**
     * 卡片内容的水平边距。
     *
     * 全项目共用 R.dimen.content_padding_h（16dp，唯一 gutter 基准）：
     * 标题、内容、页脚按钮都用它。内嵌设置卡片时卡片贴齐这层留白，
     * 卡片文字再多出 settings_card_text_inset（16dp）到 32dp，
     * 标题也由 [alignSheetTitleWithSettingsList] 同步缩进到 32dp。
     */
    private fun insetH(): Int = activity.resources.getDimensionPixelSize(R.dimen.content_padding_h)

    private fun navBarHeightPx(): Int =
        try {
            val id = activity.resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) activity.resources.getDimensionPixelSize(id) else 0
        } catch (_: Throwable) {
            0
        }

    /**
     * 给遮罩拍一张背景快照并模糊（#1105）。
     *
     * 只在卡片打开时跑一次：把内容区画进一张位图 → 降采样到 1/8 → 后台三次盒式模糊 →
     * 回主线程贴到遮罩上。刻意**不做**持续截屏：每帧截图是性能和耗电灾难，
     * 而遮罩底下的内容在卡片打开期间本来就该是静止的。
     *
     * 任何一步失败（截不到、OOM、后台队列满、卡片已关）都保持遮罩的纯色底，
     * 即回落到 `0x88000000`，观感与改造前完全一致。
     */
    private fun captureScrimBlur(decor: ViewGroup) {
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) {
            // 尺寸还没量出来（极早期的 show）：保留纯色遮罩，不冒险截一张空图。
            blurWanted = false
            return
        }
        val size =
            BitmapBlur.downsampleSize(w, h) ?: run {
                blurWanted = false
                return
            }
        val gen = generation
        // 强度档位在主线程先读出来：后台线程不再碰 SettingsStore（SharedPreferences 快照）。
        val blurRadius = BitmapBlur.radiusFor(SettingsStore.get(activity).blurStrengthIndex)
        // 截图本身必须在主线程：View.draw 不是线程安全的。
        // 只画一次、且画在降采样尺寸的画布上，省掉全分辨率位图那 1/64 之外的开销。
        // 截图位图要自己管生命周期：draw 抛异常（例如 OOM）时也要回收，不能泄漏。
        var shot: Bitmap? = null
        val small =
            try {
                val bitmap = Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888)
                shot = bitmap
                val canvas = Canvas(bitmap)
                canvas.scale(
                    size.first / w.toFloat(),
                    size.second / h.toFloat(),
                )
                decor.draw(canvas)
                bitmap
            } catch (t: Throwable) {
                AppLog
                    .e("CodaSheet", "遮罩模糊截图失败", t)
                shot?.recycle()
                shot = null
                null
            }
        if (small == null) {
            blurWanted = false
            return
        }
        Bg.run {
            val pixels =
                runCatching {
                    IntArray(small.width * small.height).also {
                        small.getPixels(it, 0, small.width, 0, 0, small.width, small.height)
                    }
                }.getOrNull()
            small.recycle()
            if (pixels == null) return@run
            val blurredPixels =
                runCatching {
                    BitmapBlur.boxBlur(pixels, size.first, size.second, blurRadius)
                }.getOrNull() ?: return@run
            val result =
                runCatching {
                    Bitmap.createBitmap(
                        blurredPixels,
                        size.first,
                        size.second,
                        Bitmap.Config.ARGB_8888,
                    )
                }.getOrNull() ?: return@run
            activity.runOnUiThread {
                // 卡片可能在模糊期间关掉或又开了一次：代际不符或已不需要就丢弃，
                // 绝不把旧快照贴到新卡片上。
                if (!blurWanted || gen != generation) {
                    result.recycle()
                    return@runOnUiThread
                }
                val image = scrimImage
                if (image == null) {
                    result.recycle()
                    return@runOnUiThread
                }
                clearScrimBitmap(image)
                // 快照本身不透明，压暗只能画在它**上面**：background 会被位图整个盖住，
                // 所以用 foreground 叠一层很淡的黑，保住卡片边缘与浅色背景的对比。
                image.foreground = ColorDrawable(BitmapBlur.BLUR_DIM)
                // 从纯色压黑淡入到模糊图：模糊是异步算出来的，直接替换会看到
                // 「先黑一下、再突然变亮变糊」的跳变。
                image.setImageAlpha(0)
                image.setImageBitmap(result)
                ObjectAnimator
                    .ofInt(image, "imageAlpha", 0, 255)
                    .setDuration(Motion.STANDARD)
                    .start()
            }
        }
    }

    /** 释放遮罩上的位图；不清会让整张快照跟着实例一直留在内存里。 */
    private fun clearScrimBitmap(image: ImageView) {
        // 只摘掉 drawable，不立刻 recycle：ImageView 可能正处于淡入动画 / 上一帧仍在
        // RenderThread 上采样，同步回收会偶发 "trying to use a recycled bitmap"。
        // 背景图是降采样小图，交给 GC 即可。
        image.setImageDrawable(null)
        image.foreground = null
    }

    /**
     * 丢弃模糊状态（关闭/复用实例时调用）。
     *
     * 先置 `blurWanted = false`：还在后台跑的模糊回来时会看到这个标志并自行回收，
     * 不会往已摘掉的视图上贴图。
     */
    private fun releaseScrimBlur() {
        blurWanted = false
        scrimImage?.let { clearScrimBitmap(it) }
        scrimImage = null
    }

    private fun matchParams(): ViewGroup.LayoutParams =
        ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )

    private fun withAlpha(
        color: Int,
        alpha: Float,
    ): Int =
        Color.argb(
            (alpha * 255).toInt(),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )

    /** 高度受限的滚动容器（紧凑模式内容上限）。 */
    private class MaxHeightScrollView(
        context: Context,
    ) : ScrollView(context) {
        var maxHeightPx: Int = Int.MAX_VALUE

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (measuredHeight > maxHeightPx) {
                setMeasuredDimension(measuredWidth, maxHeightPx)
            }
        }
    }
}
