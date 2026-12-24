package com.coda.mobileui.ui

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.BaseActivity
import com.coda.mobileui.Motion
import com.coda.mobileui.R
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.AppLog
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import android.view.ViewGroup.LayoutParams as ViewLayoutParams

/**
 * 标准半屏卡片容器（Compose 实现，#1136）。
 *
 * 与旧 `CodaSheet` 保持同一套 Builder API 与交互口径：
 * - 常规模式：从底部升起，默认停靠为「悬浮卡片」（半屏 61%，四周留距、圆角取 corner_panel）；
 *   在把手/头部操作行上拖拽可调整停靠：上拖展开为真全屏（贴满屏幕、无留距无圆角），
 *   下拖回卡片态，卡片态继续下拉关闭；
 * - 紧凑模式（compact）：高度随内容自适应（上限约 0.72 屏），仅支持下拉关闭；
 * - 顶部中央为滑动把手（无关闭按钮；关闭靠下拉、点遮罩或返回键）；
 * - 内容由调用方以 Compose 填充；确认类用「副按钮（描边）+ 主按钮（填充）」页脚；
 * - 遮罩：模糊生效（跟随系统跨窗口模糊开关或用户覆盖，见 [rememberBlurEffective]）且
 *   宿主提供 backdrop 时，用 backdrop 库模糊背后的页面内容再叠一层浅压暗；否则退回
 *   与旧版一致的纯色遮罩。
 *
 * 实现上是一层挂在 Activity decorView 顶端的 ComposeView（不占 Activity 的 setContent
 * 槽位，任何 Activity 都能弹出）。show / navigate / refreshContent / dismiss 都写
 * Compose State，由重组驱动界面，不再手工操作视图树；换页的淡出淡入用 AnimatedContent，
 * 停靠进度由 State 驱动，因此动画期间继续拖拽也不会像旧版那样与动画器抢同一份状态。
 */
class ComposeCodaSheet(
    private val activity: Activity,
) {
    companion object {
        /** 半屏卡片高度占屏高比例。 */
        private const val HALF_RATIO = 0.61f

        /** 紧凑模式内容区高度上限占屏高比例。 */
        private const val COMPACT_MAX_RATIO = 0.72f

        /** 卡片态四周留距。 */
        private const val CARD_GAP_DP = 16f

        /** 拖拽把手圆条：宽 36dp、高 4dp、圆角 2dp。 */
        private const val GRABBER_WIDTH_DP = 36f
        private const val GRABBER_HEIGHT_DP = 4f

        /**
         * 退出收尾是否仍属于当前一代。
         *
         * 退出收尾回调在退出过渡期间可能被新的 show() 抢先：若旧回调无条件移除浮层，
         * 卸掉的是新卡片刚建好的那一层。用代际号把两者隔开（与旧 CodaSheet 同口径，
         * UiGuardTest 有断言）。
         */
        internal fun shouldApplyDismiss(
            generatedAt: Long,
            current: Long,
        ): Boolean = generatedAt == current

        /**
         * 拖拽松手后的停靠去向：1 = 贴顶全屏，0 = 回卡片态，-1 = 关闭。
         *
         * 口径照搬旧 CodaSheet：往下拉超过 110dp，或超过 24dp 且是快速下滑（fling）即
         * 关闭；快速上滑且已离开卡片态 24dp 以上贴顶；快速下滑且离全屏还差 40dp 以上
         * 回卡片态；否则按半程吸附。
         */
        internal fun dockTarget(
            heightPx: Float,
            cardPx: Float,
            fullPx: Float,
            flingUp: Boolean,
            flingDown: Boolean,
            dp: (Float) -> Float,
        ): Int {
            val span = (fullPx - cardPx).coerceAtLeast(1f)
            val belowCard = cardPx - heightPx
            return when {
                belowCard > dp(110f) || (belowCard > dp(24f) && flingDown) -> -1
                flingUp && heightPx > cardPx + dp(24f) -> 1
                flingDown && heightPx < fullPx - dp(40f) -> 0
                heightPx > cardPx + span * 0.5f -> 1
                else -> 0
            }
        }

        /** 紧凑模式松手：下拉超过 80dp 或（超过 16dp 且快速下滑）关闭，否则弹回。 */
        internal fun compactShouldDismiss(
            translationPx: Float,
            flingDown: Boolean,
            dp: (Float) -> Float,
        ): Boolean = translationPx > dp(80f) || (translationPx > dp(16f) && flingDown)

        /** 松手瞬间的竖向速度（px/s，向下为正）。 */
        internal fun flingVelocityPxPerSec(
            lastRawY: Float,
            rawY: Float,
            lastMoveAt: Long,
            now: Long,
        ): Float = (rawY - lastRawY) / (now - lastMoveAt).coerceAtLeast(1L) * 1000f

        /**
         * 面板高度。
         *
         * 常规模式：从卡片态 61% 到全屏的线性插值（dockProgress 0..1）；
         * 紧凑模式：内容自适应（WRAP），上限 0.72 屏。
         */
        internal fun panelHeightDp(
            fullDp: Float,
            dockProgress: Float,
            compact: Boolean,
        ): Dp {
            if (compact) return Dp.Unspecified
            val card = fullDp * HALF_RATIO
            return Dp(card + (fullDp - card) * dockProgress.coerceIn(0f, 1f))
        }

        /** 面板与屏幕的间距：卡片态 16dp，全屏态 0（紧凑模式始终 16dp）。 */
        internal fun panelGapDp(
            dockProgress: Float,
            compact: Boolean,
        ): Dp = Dp(CARD_GAP_DP * (if (compact) 1f else (1f - dockProgress.coerceIn(0f, 1f))))

        /** 面板圆角：卡片态取 corner_panel，全屏态 0（紧凑模式始终保持）。 */
        internal fun panelCornerDp(
            cornerBaseDp: Float,
            dockProgress: Float,
            compact: Boolean,
        ): Dp = Dp(cornerBaseDp * (if (compact) 1f else (1f - dockProgress.coerceIn(0f, 1f))))
    }

    /** 当前页的描述（builder 字段打包）。 */
    internal data class PageSpec(
        /** 换页计数：navigate 时自增，AnimatedContent 只按它换页（标题/按钮等字段更新不触发过渡）。 */
        val navKey: Int = 0,
        val title: String? = null,
        val subtitle: String? = null,
        val headerActionText: String? = null,
        val headerActionBlock: ((ComposeCodaSheet) -> Unit)? = null,
        val contentBlock: (@Composable ColumnScope.() -> Unit)? = null,
        val primaryText: String? = null,
        val primaryBlock: ((ComposeCodaSheet) -> Unit)? = null,
        val secondaryText: String? = null,
        val secondaryBlock: ((ComposeCodaSheet) -> Unit)? = null,
    ) {
        /**
         * 这一页是否真的定义了内容。
         *
         * navigate 时新页若什么都没定义（回调只做了别的事），必须把旧页原样填回去，
         * 否则卡片会变空白不可用（与旧 CodaSheet 的 PageSnapshot 口径一致）。
         */
        fun isDefined(): Boolean =
            title != null || subtitle != null || headerActionText != null ||
                headerActionBlock != null || contentBlock != null || primaryText != null ||
                primaryBlock != null || secondaryText != null || secondaryBlock != null
    }

    // ---- builder 字段（只在主线程改；commitPage 把快照写进组合读取的 State） ----
    private var contentBlock: (@Composable ColumnScope.() -> Unit)? = null
    private var titleText: String? = null
    private var subtitleText: String? = null
    private var headerActionText: String? = null
    private var headerActionBlock: ((ComposeCodaSheet) -> Unit)? = null
    private var primaryText: String? = null
    private var primaryBlock: ((ComposeCodaSheet) -> Unit)? = null
    private var secondaryText: String? = null
    private var secondaryBlock: ((ComposeCodaSheet) -> Unit)? = null
    private var onDismissBlock: (() -> Unit)? = null
    private var compactMode = false

    /**
     * 当前这一页对「点遮罩 / 按返回 / 下拉关闭」的处理（#1097）。
     *
     * 子页（如「登录站点」选择器、接口类型选择器）关掉不该等于把整条流程收掉：
     * 给了这个块，用户手势就走它而不 dismiss 卡片。换页（navigate）时复位，
     * 空页回滚时恢复旧页的块（与旧 CodaSheet 的 onCloseRequestBlock 口径一致）。
     */
    private var onCloseRequestBlock: (() -> Unit)? = null

    /** 组合层的停靠状态引用：dismiss 被当前页接管时用它把拖拽位移/高度复位。 */
    private var dockState: DockState? = null

    // ---- 组合层状态（Compose 观察这些 State 驱动重组） ----
    private val visibleState = mutableStateOf(false)
    private val generationState = mutableStateOf(0L)
    private val navKeyState = mutableIntStateOf(0)
    private val pageState = mutableStateOf(PageSpec())

    private var overlay: ComposeView? = null
    private var backCallback: OnBackPressedCallback? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 已关闭、退出收尾尚未执行的 onDismiss 链（对应窗口上那一代浮层）。 */
    private var pendingDismissBlock: (() -> Unit)? = null

    var isShowing: Boolean = false
        private set

    private fun commitPage() {
        pageState.value =
            PageSpec(
                navKey = navKeyState.value,
                title = titleText,
                subtitle = subtitleText,
                headerActionText = headerActionText,
                headerActionBlock = headerActionBlock,
                contentBlock = contentBlock,
                primaryText = primaryText,
                primaryBlock = primaryBlock,
                secondaryText = secondaryText,
                secondaryBlock = secondaryBlock,
            )
    }

    fun title(text: String): ComposeCodaSheet =
        apply {
            titleText = text
            commitPage()
        }

    fun subtitle(text: String): ComposeCodaSheet =
        apply {
            subtitleText = text
            commitPage()
        }

    fun headerAction(
        text: String,
        block: (ComposeCodaSheet) -> Unit,
    ): ComposeCodaSheet =
        apply {
            headerActionText = text
            headerActionBlock = block
            commitPage()
        }

    fun content(block: @Composable ColumnScope.() -> Unit): ComposeCodaSheet =
        apply {
            contentBlock = block
            commitPage()
        }

    fun primaryAction(
        text: String,
        block: (ComposeCodaSheet) -> Unit,
    ): ComposeCodaSheet =
        apply {
            primaryText = text
            primaryBlock = block
            commitPage()
        }

    /** 页脚次要按钮（与主按钮并排，描边样式）。 */
    fun secondaryAction(
        text: String,
        block: (ComposeCodaSheet) -> Unit,
    ): ComposeCodaSheet =
        apply {
            secondaryText = text
            secondaryBlock = block
            commitPage()
        }

    /**
     * 注册关闭回调，**叠加而不是覆盖**（#749）。
     *
     * 同一个 sheet 可能被多方绑定：OAuthAccountsSheet 自己注册了清理，attachTo 的
     * 绑定方又注册一次。单回调赋值会让后者顶掉前者，导致列表线程泄漏、closed 永不置位。
     * 按注册顺序依次执行；其中一个抛异常不影响其余清理（包括链尾那一个）。
     */
    fun onDismiss(block: () -> Unit): ComposeCodaSheet =
        apply {
            val guarded = {
                try {
                    block()
                } catch (e: Exception) {
                    AppLog.w("CodaSheet", "dismiss 回调失败：${e.message}")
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
    fun compact(): ComposeCodaSheet =
        apply {
            compactMode = true
        }

    /**
     * 由当前这一页接管「点遮罩 / 按返回 / 下拉关闭」（#1097）。
     *
     * 子页（如选站点这种可以退回上一页的选择器）用它在同一张卡片里退回，
     * 而不是把整条流程连同卡片一起关掉。换页时自动复位，不会带到下一页。
     */
    fun onCloseRequest(block: () -> Unit): ComposeCodaSheet =
        apply {
            onCloseRequestBlock = block
        }

    /**
     * 摘掉正在收尾的上一代浮层并派发它的 onDismiss 链。
     *
     * 退出过渡结束前又 show 一次时，旧浮层还在窗口上；先把它拿掉、补一次关闭回调，
     * 让调用方有机会复位自己的状态，然后旧代的收尾会因代际不符而跳过。
     */
    private fun abandonClosingSheet() {
        val old = overlay ?: return
        val decor = activity.window?.decorView as? ViewGroup
        decor?.removeView(old)
        overlay = null
        detachBackCallback()
        val block = pendingDismissBlock
        pendingDismissBlock = null
        // 被补发的旧链已消费；若它就是当前登记的链（同一实例关闭后再 show 的复用场景），
        // 一并清掉，避免下次 dismiss 重复触发上一轮的清理回调。
        if (block != null && onDismissBlock === block) onDismissBlock = null
        block?.invoke()
        generationState.value += 1
    }

    /** 显示半屏卡片（常规模式默认停靠卡片态；紧凑模式自适应内容高度）。 */
    fun show() {
        if (isShowing) return
        // dismiss 回调链跨 show 保留：调用方普遍是 `.onDismiss { … }.show()` 的流式写法，
        // 回调注册在 show 之前、属于新生命周期，show 里清链会把它们全丢掉。
        abandonClosingSheet()
        // 旧链的关闭回调里可能又调用了一次 show()：那次已经建好新浮层并把 isShowing
        // 置回 true，这里必须收手，否则会再建一个浮层覆盖引用。
        if (isShowing) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        generationState.value += 1
        pendingDismissBlock = null
        // 新一轮展示从干净状态开始：上一轮页面注册的关闭拦截不能带到新卡片上（OCR medium）。
        onCloseRequestBlock = null
        navKeyState.value += 1
        commitPage()
        val view =
            ComposeView(activity).apply {
                // 浮层随 Activity 销毁一起丢弃，不需要跨配置保存状态：与旧 CodaSheet 一样，
                // 重建后卡片直接消失，不自动恢复。
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                // 浮层是独立的组合（挂在 decorView 上，不在 Activity 的 setCodaContent 组合里），
                // 必须自己套 CodaTheme，否则 MaterialTheme.colorScheme 会退回 Compose 默认配色，
                // 与页面/色板对不上。
                setContent { CodaTheme { ComposeCodaSheetLayer() } }
            }
        decor.addView(
            view,
            ViewGroup.LayoutParams(
                ViewLayoutParams.MATCH_PARENT,
                ViewLayoutParams.MATCH_PARENT,
            ),
        )
        overlay = view
        visibleState.value = true
        isShowing = true
        installBackCallback()
    }

    /**
     * 展示后更新内容（整块替换，标题/副标题/页脚/操作行按当前字段一起重组）。
     *
     * 调用方可能在内容就位后才补 primaryAction / secondaryAction / headerAction
     * （如异步完成后才给「打开工作区」），所以不是只替换正文，而是按最新字段重排整页；
     * 字段全空时页脚与操作行随之消失（与旧 CodaSheet 的 rebuildFooter 口径一致）。
     */
    fun refreshContent(block: @Composable ColumnScope.() -> Unit) {
        contentBlock = block
        commitPage()
    }

    /**
     * 在同一个卡片里换到下一页，不关闭卡片。
     *
     * 保留卡片容器，只把标题、内容与底部按钮整块换掉，做一次淡出 + 轻微位移的交叉过渡，
     * 看起来就是同一张卡片换了内容。dismiss 回调**不**随翻页清空：它是卡片级清理，
     * 多步 navigate 的流程只在开头注册一次。
     */
    fun navigate(block: ComposeCodaSheet.() -> Unit) {
        if (!isShowing) return
        val old = pageState.value
        // 换页前清空当前页描述，让 block 重新填写（block 只描述新页的字段）。
        titleText = null
        subtitleText = null
        headerActionText = null
        headerActionBlock = null
        primaryText = null
        primaryBlock = null
        secondaryText = null
        secondaryBlock = null
        contentBlock = null
        val oldCloseRequest = onCloseRequestBlock
        onCloseRequestBlock = null
        block()
        val fresh =
            PageSpec(
                title = titleText,
                subtitle = subtitleText,
                headerActionText = headerActionText,
                headerActionBlock = headerActionBlock,
                contentBlock = contentBlock,
                primaryText = primaryText,
                primaryBlock = primaryBlock,
                secondaryText = secondaryText,
                secondaryBlock = secondaryBlock,
            )
        if (!fresh.isDefined()) {
            // 新页什么都没定义：把旧页原样填回去，卡片保持可用而不是空白。
            titleText = old.title
            subtitleText = old.subtitle
            headerActionText = old.headerActionText
            headerActionBlock = old.headerActionBlock
            primaryText = old.primaryText
            primaryBlock = old.primaryBlock
            secondaryText = old.secondaryText
            secondaryBlock = old.secondaryBlock
            contentBlock = old.contentBlock
            // 空页回滚也要把关闭拦截带回来：否则视觉上回到了旧页，遮罩/返回
            // 却不再被旧页接管，会把整条流程关掉（与旧 CodaSheet 同口径）。
            onCloseRequestBlock = oldCloseRequest
        }
        navKeyState.value += 1
        commitPage()
    }

    /**
     * 关闭半屏卡片（播放退出过渡后移除浮层，再派发 onDismiss 链）。
     *
     * [force] 用于程序性关闭（流程结束、超时、收尾）：跳过当前页的关闭拦截，
     * 真的把卡片关掉。用户手势（遮罩 / 返回 / 下拉）走 [dismiss]，会被当前页接管。
     */
    fun dismiss(force: Boolean = false) {
        if (!isShowing) return
        // 当前页自己接管了关闭手势：让它决定是退回上一页还是真的关掉（#1097）。
        if (!force) {
            val onCloseRequest = onCloseRequestBlock
            if (onCloseRequest != null) {
                // 拖拽关/下滑手势造成的位移/高度先复位：否则卡片会停在被拖的位置/
                // 缩小的形态里，只换内容（与旧 CodaSheet 同口径，OCR medium）。
                dockState?.let {
                    it.dockProgress = 0f
                    it.compactOffset = 0f
                }
                onCloseRequest()
                return
            }
        }
        // 真正关闭（含 force）：当前页的关闭拦截随之作废，别留给下一次 show() 复用（OCR medium）。
        onCloseRequestBlock = null
        isShowing = false
        // 记下这次关闭的代际与回调：退出收尾前可能又 show 一次，
        // 那时清理与回调都由 show 侧的 abandonClosingSheet 负责。
        val myGen = ++generationState.value
        pendingDismissBlock = onDismissBlock
        val view = overlay
        if (view == null) {
            // 没有浮层可关也要派发回调：权限/输入对话框靠 onDismiss 复位 responded/pending，
            // 静默丢链会让调用方永久以为卡片还开着。
            // 返回键回调也必须先摘掉：否则它留在 Activity 上一直吞返回键（OCR medium）。
            detachBackCallback()
            val block = pendingDismissBlock
            pendingDismissBlock = null
            if (block != null && onDismissBlock === block) onDismissBlock = null
            block?.invoke()
            return
        }
        detachBackCallback()
        visibleState.value = false
        // 退出过渡结束后收尾：移除浮层、清引用、派发回调。收尾只跑一次。
        handler.postDelayed(
            {
                if (shouldApplyDismiss(myGen, generationState.value)) {
                    (view.parent as? ViewGroup)?.removeView(view)
                    if (overlay === view) overlay = null
                    val block = pendingDismissBlock
                    pendingDismissBlock = null
                    if (block != null && onDismissBlock === block) onDismissBlock = null
                    block?.invoke()
                }
            },
            Motion.STANDARD,
        )
    }

    private fun installBackCallback() {
        val host = activity as? ComponentActivity ?: return
        detachBackCallback()
        val cb =
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    dismiss()
                }
            }
        backCallback = cb
        host.onBackPressedDispatcher.addCallback(host, cb)
    }

    private fun detachBackCallback() {
        backCallback?.let {
            it.isEnabled = false
            it.remove()
        }
        backCallback = null
    }

    // ------------------------- Compose 组合 -------------------------

    /** 浮层根：状态都在这里读，show/dismiss/navigate 触发重组。 */
    @Composable
    @Suppress("FunctionName")
    private fun ComposeCodaSheetLayer() {
        val visible = visibleState.value
        val spec = pageState.value
        val navKey = navKeyState.value
        val compact = compactMode
        val backdrop = remember(activity) { (activity as? BaseActivity)?.codaBackdrop }
        val blurEffective = rememberBlurEffective(SettingsStore.KEY_BLUR_SHEET_SCRIM)
        val blurRadiusPx = rememberBlurRadiusPx()
        // 浮层是独立的 ComposeView，不走 Activity 的内容区 insets 分发：这里自己读
        // （Compose 的 WindowInsets 是 State 驱动的，键盘弹起会自动重组）。
        // 应用是 edge-to-edge，Android 11 起 adjustResize 不再缩小窗口，键盘弹起时
        // 必须自己把整张卡片抬到 IME 上面。
        val insetsDensity = LocalDensity.current
        val imeBottom = WindowInsets.ime.getBottom(insetsDensity)
        val navBottom = WindowInsets.navigationBars.getBottom(insetsDensity)
        val safeTop = WindowInsets.statusBars.getBottom(insetsDensity)
        val density = insetsDensity

        if (!visible && overlay == null) return

        // 停靠状态挂在这里而不是换页的 key 里：navigate 只重置面板内部，停靠进度保留。
        val dock = remember { DockState() }
        dockState = dock
        Box(Modifier.fillMaxSize()) {
            // 遮罩：点击关闭。模糊生效时用 backdrop 模糊背后的页面再叠浅压暗，否则纯色。
            Scrim(
                visible = visible,
                backdrop = backdrop,
                blurEnabled = blurEffective,
                blurRadiusPx = blurRadiusPx,
                onDismissRequest = { dismiss() },
            )
            // 面板：底部对齐，底下让出键盘高度。
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(bottom = with(density) { imeBottom.toDp() }),
            ) {
                key(navKey) {
                    SheetPanel(
                        visible = visible,
                        spec = spec,
                        compact = compact,
                        dock = dock,
                        navBottomPx = navBottom,
                        safeTopPx = safeTop,
                        onDismissRequest = { dismiss() },
                        invoke = { block -> block(this@ComposeCodaSheet) },
                    )
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun Scrim(
        visible: Boolean,
        backdrop: Backdrop?,
        blurEnabled: Boolean,
        blurRadiusPx: Float,
        onDismissRequest: () -> Unit,
    ) {
        val alpha by
            animateFloatAsState(
                targetValue = if (visible) 1f else 0f,
                animationSpec = tween(Motion.STANDARD.toInt(), easing = FastOutSlowInEasing),
                label = "sheetScrimAlpha",
            )
        val blurBackdrop = backdrop
        val canBlur = blurEnabled && blurBackdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val click =
            Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "关闭",
                onClick = onDismissRequest,
            )
        val modifier =
            if (canBlur) {
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { this.alpha = alpha }
                    .drawBackdrop(
                        backdrop = blurBackdrop,
                        shape = { RectangleShape },
                        effects = { blur(blurRadiusPx) },
                    ).background(BlurScrimDim)
                    .then(click)
            } else {
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { this.alpha = alpha }
                    .background(FallbackScrimDim)
                    .then(click)
            }
        Box(modifier)
    }

    /**
     * 停靠/拖拽状态。
     *
     * 常规模式：dockProgress 0 = 卡片态（61% 屏高），1 = 全屏；拖拽中直接改它，
     * 松手后按阈值吸附（或关闭）。紧凑模式只记录 translationY 平移。
     */
    private class DockState {
        var dockProgress by mutableFloatStateOf(0f)
        var compactOffset by mutableFloatStateOf(0f)
    }

    @Composable
    @Suppress("FunctionName")
    private fun SheetPanel(
        visible: Boolean,
        spec: PageSpec,
        compact: Boolean,
        dock: DockState,
        navBottomPx: Int,
        safeTopPx: Int,
        onDismissRequest: () -> Unit,
        invoke: (ComposeCodaSheet.() -> Unit) -> Unit,
    ) {
        val density = LocalDensity.current
        val densityDensity = density.density
        val dpScale = densityDensity

        fun dp(v: Float): Float = v * dpScale
        val cornerBaseDp = dimensionResource(R.dimen.corner_panel).value
        val insetH = dimensionResource(R.dimen.content_padding_h)
        val visibility by
            animateFloatAsState(
                targetValue = if (visible) 1f else 0f,
                animationSpec = tween(Motion.STANDARD.toInt(), easing = FastOutSlowInEasing),
                label = "sheetVisibility",
            )
        // 停靠进度是「状态」：拖拽中写、松手后吸附写、动画由它插值；
        // 不用 Animatable 是因为拖拽中每帧都在改它，动画与手势不能抢同一份值。
        val flingThreshold =
            remember(activity) {
                ViewConfiguration.get(activity).scaledMinimumFlingVelocity.toFloat()
            }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val fullPx = constraints.maxHeight.toFloat()
            val cardPx = fullPx * HALF_RATIO
            val minPx = cardPx * 0.42f
            val spanPx = (fullPx - cardPx).coerceAtLeast(1f)
            val fullDp = constraints.maxHeight / densityDensity
            val dockProgress = dock.dockProgress
            val shape =
                RoundedCornerShape(panelCornerDp(cornerBaseDp, dockProgress, compact))
            val gapDp = panelGapDp(dockProgress, compact)
            val topSafeDp = with(density) { (safeTopPx + dp(4f)).toDp() }
            val footerBottomDp = with(density) { (dp(24f) + navBottomPx * dockProgress).toDp() }
            // 面板的入场/退场位移（px）：与旧版一致，从面板高度 + 卡片留距处升起/沉下。
            // 紧凑模式高度未知（内容自适应），按内容上限估一个上界。
            val enterShiftPx =
                if (compact) {
                    fullPx * COMPACT_MAX_RATIO + with(density) { CARD_GAP_DP.dp.toPx() }
                } else {
                    cardPx + with(density) { (CARD_GAP_DP * (1f - dockProgress)).dp.toPx() }
                }

            // 拖拽挂把手区（把手行 + 头部操作行），与旧 CodaSheet 的 dragArea 一致。
            val dragModifier =
                Modifier.pointerInput(compact, fullPx, cardPx) {
                    var startRawY = 0f
                    var startTrans = 0f
                    var startH = 0f
                    var lastH = 0f
                    var prevRawY = 0f
                    var prevAt = 0L
                    var lastRawY = 0f
                    var lastMoveAt = 0L
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            startRawY = offset.y
                            startTrans = dock.compactOffset
                            startH = if (compact) 0f else cardPx + spanPx * dock.dockProgress
                            lastH = startH
                            val now = SystemClock.uptimeMillis()
                            prevRawY = offset.y
                            prevAt = now
                            lastRawY = offset.y
                            lastMoveAt = now
                        },
                        onVerticalDrag = { change, _ ->
                            change.consume()
                            val dy = change.position.y - startRawY
                            if (compact) {
                                // 紧凑模式：仅向下拖（关），向上阻尼。
                                var t = startTrans + dy
                                if (t < 0f) t = t * 0.3f
                                dock.compactOffset = t
                            } else {
                                // 常规模式：直接调整高度（上拖变大、下拖变小），越界阻尼。
                                var h = startH - dy
                                if (h > fullPx) h = fullPx + ((h - fullPx) * 0.35f)
                                if (h < minPx) h = minPx
                                lastH = h
                                dock.dockProgress = ((h - cardPx) / spanPx).coerceIn(0f, 1f)
                            }
                            val now = SystemClock.uptimeMillis()
                            prevRawY = lastRawY
                            prevAt = lastMoveAt
                            lastRawY = change.position.y
                            lastMoveAt = now
                        },
                        onDragEnd = {
                            // 松手瞬间的速度：用最后一次移动与当前时间估算（检测器不再给速度）。
                            val now = SystemClock.uptimeMillis()
                            val vy =
                                flingVelocityPxPerSec(prevRawY, lastRawY, prevAt, lastMoveAt)
                                    .let { if (now - lastMoveAt > 80L) 0f else it }
                            val flingDown = vy > flingThreshold * 1.1f
                            val flingUp = vy < -flingThreshold * 1.1f
                            if (compact) {
                                if (compactShouldDismiss(dock.compactOffset, flingDown, ::dp)) {
                                    onDismissRequest()
                                } else {
                                    dock.compactOffset = 0f
                                }
                            } else {
                                when (dockTarget(lastH, cardPx, fullPx, flingUp, flingDown, ::dp)) {
                                    -1 -> onDismissRequest()
                                    1 -> dock.dockProgress = 1f
                                    else -> dock.dockProgress = 0f
                                }
                            }
                        },
                        onDragCancel = {
                            if (compact) {
                                dock.compactOffset = 0f
                            } else {
                                dock.dockProgress = if (lastH > cardPx + spanPx * 0.5f) 1f else 0f
                            }
                        },
                    )
                }

            Surface(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = gapDp)
                        .padding(bottom = gapDp)
                        // 面板空白处也要吃掉点击：Compose 命中测试会把落在非交互区域的点击
                        // 透传给下层同级 Scrim 的 clickable，点卡片正文就把整张卡片关了（OCR high）。
                        .pointerInput(Unit) { detectTapGestures { } }
                        .then(
                            if (compact) {
                                Modifier.heightIn(max = with(density) { (fullDp * COMPACT_MAX_RATIO).toDp() })
                            } else {
                                Modifier.height(panelHeightDp(fullDp, dockProgress, compact = false))
                            },
                        ).graphicsLayer {
                            translationY =
                                (if (compact) dock.compactOffset else 0f) +
                                (1f - visibility) * enterShiftPx
                            transformOrigin = TransformOrigin(0.5f, 1f)
                        }.shadow(
                            elevation = Dp(24f * (if (compact) 1f else (1f - dockProgress))),
                            shape = shape,
                            clip = false,
                        ),
                shape = shape,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
            ) {
                Column(Modifier.fillMaxSize()) {
                    // 拖拽区：把手行 + 可选头部操作行。
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(dragModifier)
                                .padding(top = if (compact) 0.dp else topSafeDp * dockProgress),
                    ) {
                        // 把手行：高 20dp，中央 36x4 圆条；全屏态顶部避让状态栏。
                        Box(
                            modifier = Modifier.fillMaxWidth().height(20.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(width = GRABBER_WIDTH_DP.dp, height = GRABBER_HEIGHT_DP.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)),
                            )
                        }
                        if (!spec.headerActionText.isNullOrEmpty()) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = insetH, end = insetH, top = 6.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = spec.headerActionText,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 14.sp,
                                    modifier =
                                        Modifier
                                            .clip(RoundedCornerShape(20.dp))
                                            .border(
                                                width = 1.dp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                                                shape = RoundedCornerShape(20.dp),
                                            ).clickable { invoke { spec.headerActionBlock?.invoke(this) } }
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                    // 内容滚动区：标题/副标题 + 调用方内容（换页时整体淡出淡入）。
                    val contentModifier =
                        Modifier
                            .weight(1f, fill = !compact)
                            .fillMaxWidth()
                    AnimatedContent(
                        targetState = spec,
                        // 只有 navigate 换页（navKey 变）才播淡出淡入；refreshContent/title()
                        // 等原地更新字段时直接更新内容，不闪一次换页过渡。
                        contentKey = { it.navKey },
                        transitionSpec = {
                            (
                                fadeIn(tween(Motion.QUICK.toInt(), easing = FastOutSlowInEasing)) +
                                    slideInHorizontally { it / 14 }
                            ) togetherWith
                                (
                                    fadeOut(tween(Motion.QUICK.toInt())) +
                                        slideOutHorizontally { -it / 14 }
                                )
                        },
                        label = "sheetPage",
                        modifier = contentModifier,
                    ) { page ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(start = insetH, end = insetH, bottom = 20.dp),
                        ) {
                            if (!page.title.isNullOrEmpty()) {
                                Text(
                                    text = page.title,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            if (!page.subtitle.isNullOrEmpty()) {
                                Text(
                                    text = page.subtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 14.sp,
                                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                                )
                            }
                            page.contentBlock?.invoke(this)
                        }
                    }
                    // 页脚按钮（可选：单主按钮，或 副+主 双按钮）
                    if (spec.primaryText != null || spec.secondaryText != null) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = insetH,
                                        end = insetH,
                                        top = 10.dp,
                                        bottom = footerBottomDp,
                                    ),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (spec.secondaryText != null) {
                                SheetFooterButton(
                                    label = spec.secondaryText,
                                    filled = false,
                                    onClick = { invoke { spec.secondaryBlock?.invoke(this) } },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (spec.primaryText != null) {
                                SheetFooterButton(
                                    label = spec.primaryText,
                                    filled = true,
                                    onClick = { invoke { spec.primaryBlock?.invoke(this) } },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun SheetFooterButton(
        label: String,
        filled: Boolean,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val shape = RoundedCornerShape(dimensionResource(R.dimen.corner_panel))
        if (filled) {
            Button(
                onClick = onClick,
                shape = shape,
                modifier = modifier.height(52.dp),
            ) {
                Text(label, fontSize = 15.sp)
            }
        } else {
            OutlinedButton(
                onClick = onClick,
                shape = shape,
                modifier = modifier.height(52.dp),
            ) {
                Text(label, fontSize = 15.sp)
            }
        }
    }
}
