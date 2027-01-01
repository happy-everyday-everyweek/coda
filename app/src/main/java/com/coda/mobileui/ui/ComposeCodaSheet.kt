package com.coda.mobileui.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.coda.mobileui.R
import com.coda.mobileui.core.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import android.view.ViewGroup.LayoutParams as ViewLayoutParams
import androidx.compose.ui.semantics.dismiss as dismissAction

/** 由宿主提供遮罩外观；普通 Activity 不需要链接模糊库。 */
interface SheetScrimHost {
    @Composable
    fun sheetScrimModifier(): Modifier
}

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

        /** 浮层直接挂在 decor 上；dismiss 后到动画收尾前仍挡住正文手势，不能只看 isShowing。 */
        internal fun hasAttachedOverlay(activity: Activity): Boolean {
            val decor = activity.window?.decorView as? ViewGroup ?: return false
            return (0 until decor.childCount).any { decor.getChildAt(it) is ComposeView }
        }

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

        /** 紧凑模式的高度上限（输入与输出都是 dp，不能再经过 Density.toDp 换算）。 */
        internal fun compactMaxHeightDp(fullDp: Float): Dp = Dp(fullDp * COMPACT_MAX_RATIO)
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
    private val pageState = mutableStateOf(PageSpec())

    private var overlay: ComposeView? = null
    private var backCallback: OnBackPressedCallback? = null
    private val handler = Handler(Looper.getMainLooper())

    private val hostLifecycle get() = (activity as? LifecycleOwner)?.lifecycle
    private val hostDestroyed: Boolean
        get() = activity.isDestroyed || hostLifecycle?.currentState == Lifecycle.State.DESTROYED

    // DisposeOnDetachedFromWindow 只释放组合，不会派发业务清理。观察到退出动画真正结束为止。
    private val destroyObserver =
        LifecycleEventObserver { _, event ->
            // 进入后台后没有帧时钟，已开始的退出不能一直占有窗口和清理回调。
            if (event == Lifecycle.Event.ON_STOP && !isShowing) finishDismiss()
            if (event == Lifecycle.Event.ON_DESTROY) finishDismiss(destroyed = true)
        }

    /** 已关闭、退出收尾尚未执行的 onDismiss 链（对应窗口上那一代浮层）。 */
    private var pendingDismissBlock: (() -> Unit)? = null

    var isShowing: Boolean = false
        private set

    /** dismiss 时立即失效，不能等退出动画后的 onDismiss。调用方仍需核对异步任务的身份。 */
    internal val canReceiveResults: Boolean
        get() = isShowing && !activity.isFinishing && !hostDestroyed

    private fun commitPage(navKey: Int = pageState.value.navKey) {
        pageState.value =
            PageSpec(
                navKey = navKey,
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
            if (hostDestroyed) return@apply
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
            if (!hostDestroyed) onCloseRequestBlock = block
        }

    /** 普通退出、退出被新一代抢先、宿主销毁三条路径共用收尾。先摘引用，再允许回调重入。 */
    private fun finishDismiss(destroyed: Boolean = false) {
        handler.removeCallbacksAndMessages(null)
        hostLifecycle?.removeObserver(destroyObserver)
        detachBackCallback()
        val old = overlay
        overlay = null
        dockState = null
        val block = if (isShowing) onDismissBlock else pendingDismissBlock
        pendingDismissBlock = null
        if (destroyed) {
            // 销毁不走子页的 onCloseRequest，也不派发退出期间为「下一次展示」注册的回调。
            generationState.value += 1
            isShowing = false
            visibleState.value = false
            onDismissBlock = null
            onCloseRequestBlock = null
            clearPageFields()
            pageState.value = PageSpec()
        }
        try {
            if (old != null) (old.parent as? ViewGroup)?.removeView(old)
        } finally {
            block?.invoke()
        }
    }

    /** 显示半屏卡片（常规模式默认停靠卡片态；紧凑模式自适应内容高度）。 */
    fun show() {
        if (isShowing || hostDestroyed || activity.isFinishing) return
        // 先占代际：旧链可能同步 show() 甚至马上 dismiss()，只检查 isShowing 会遗留浮层。
        val myGen = ++generationState.value
        if (overlay != null) finishDismiss()
        if (myGen != generationState.value || hostDestroyed || activity.isFinishing) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        // 新一轮展示从干净状态开始：上一轮页面注册的关闭拦截不能带到新卡片上（OCR medium）。
        onCloseRequestBlock = null
        commitPage(navKey = pageState.value.navKey + 1)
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
        hostLifecycle?.addObserver(destroyObserver)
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

    private fun clearPageFields() {
        titleText = null
        subtitleText = null
        headerActionText = null
        headerActionBlock = null
        primaryText = null
        primaryBlock = null
        secondaryText = null
        secondaryBlock = null
        contentBlock = null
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
        val myGen = generationState.value
        val old = pageState.value
        // 换页前清空当前页描述，让 block 重新填写（block 只描述新页的字段）。
        clearPageFields()
        val oldCloseRequest = onCloseRequestBlock
        onCloseRequestBlock = null
        block()
        // 换页回调也可能同步关闭或重开；不能把旧页的回调回滚到已销毁或新一代卡片。
        if (!isShowing || myGen != generationState.value) return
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
            commitPage()
            return
        }
        commitPage(navKey = old.navKey + 1)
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
                dockState?.settle(expanded = false)
                onCloseRequest()
                return
            }
        }
        // 真正关闭（含 force）：当前页的关闭拦截随之作废，别留给下一次 show() 复用（OCR medium）。
        onCloseRequestBlock = null
        isShowing = false
        // 退出收尾前可能又 show 一次，那时由 show 同步收尾。
        val myGen = ++generationState.value
        pendingDismissBlock = onDismissBlock
        // 关闭时转移回调所有权：退出期间注册的回调只属于下一次展示。
        onDismissBlock = null
        detachBackCallback()
        visibleState.value = false
        if (overlay == null) {
            finishDismiss()
            return
        }
        // 正常关闭由组合在面板、遮罩都结束后收尾（含系统动画倍率）。尚未组合或
        // 宿主已停帧时没有可播放的过渡，仍异步派发以保持 dismiss 的回调顺序。
        if (dockState == null || overlay?.isShown != true || hostLifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == false) {
            handler.post {
                if (shouldApplyDismiss(myGen, generationState.value)) finishDismiss()
            }
        }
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
        val compact = compactMode
        val scrimModifier =
            if (activity is SheetScrimHost) {
                activity.sheetScrimModifier()
            } else {
                Modifier.background(FallbackScrimDim)
            }
        // 浮层是独立的 ComposeView，不走 Activity 的内容区 insets 分发：这里自己读
        // （Compose 的 WindowInsets 是 State 驱动的，键盘弹起会自动重组）。
        // 应用是 edge-to-edge，Android 11 起 adjustResize 不再缩小窗口，键盘弹起时
        // 必须自己把整张卡片抬到 IME 上面。
        val insetsDensity = LocalDensity.current
        // statusBars 类型的 inset 只有 top 分量（getBottom 恒为 0）：取 getTop 才能正确避让状态栏。
        val safeTop = WindowInsets.statusBars.getTop(insetsDensity)

        if (!visible && overlay == null) return

        // 停靠状态挂在这里而不是换页的 key 里：navigate 只重置面板内部，停靠进度保留。
        val scope = rememberCoroutineScope()
        val settleSpec = CodaMotion.fastSpatialSpec<Float>()
        val dock = remember(scope, settleSpec) { DockState(scope, settleSpec) }
        DisposableEffect(dock) {
            dockState = dock
            onDispose { if (dockState === dock) dockState = null }
        }
        // 入场/退场进度：用 Animatable 从 0 起播。show() 在 ComposeView 首次组合前就把
        // visibleState 置 true，animateFloatAsState 会直接以 1f 为初值，入场动画永不播放
        // （OCR medium）；从 0 起播才能让面板从下方升起、遮罩淡入。
        val panel = remember { Animatable(0f) }
        val scrim = remember { Animatable(0f) }
        val slideSpec = CodaMotion.defaultSpatialSpec<Float>()
        val fadeSpec = CodaMotion.defaultEffectsSpec<Float>()
        val myGen = generationState.value
        LaunchedEffect(visible, slideSpec, fadeSpec) {
            val target = if (visible) 1f else 0f
            coroutineScope {
                launch { scrim.animateTo(target, fadeSpec) }
                panel.animateTo(target, slideSpec)
            }
            if (!visible && shouldApplyDismiss(myGen, generationState.value)) finishDismiss()
        }
        Box(Modifier.fillMaxSize()) {
            // 遮罩：点击关闭。模糊生效时用 backdrop 模糊背后的页面再叠浅压暗，否则纯色。
            Scrim(
                visibility = { scrim.value.coerceIn(0f, 1f) },
                appearance = scrimModifier,
                onDismissRequest = { dismiss() },
            )
            // 面板：底部对齐，底下让出键盘高度。
            // Edge-to-edge 下 IME 通常包含导航栏，但分屏/短屏设备并不总是如此；
            // 统一扣除两者的较大值，避免页脚落在导航栏或键盘后面。
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
            ) {
                // 面板本身不随换页重建；只让 AnimatedContent 按 navKey 切换内容与过渡。
                SheetPanel(
                    visibility = { panel.value.coerceIn(0f, 1f) },
                    spec = spec,
                    compact = compact,
                    dock = dock,
                    safeTopPx = safeTop,
                    onDismissRequest = { dismiss() },
                    invoke = { block -> if (isShowing) block(this@ComposeCodaSheet) },
                )
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun Scrim(
        visibility: () -> Float,
        appearance: Modifier,
        onDismissRequest: () -> Unit,
    ) {
        val closeLabel = stringResource(R.string.sheet_close)
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { this.alpha = visibility() }
                .then(appearance)
                .semantics { contentDescription = closeLabel }
                .clickable(
                    enabled = visibleState.value,
                    role = Role.Button,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest,
                ),
        )
    }

    /**
     * 停靠/拖拽状态。
     *
     * 常规模式：dockProgress 0 = 卡片态（61% 屏高），1 = 全屏；拖拽中直接改它，
     * 松手后按阈值吸附（或关闭）。卡片态继续下拉或紧凑模式拖动时，改用 dragOffset 平移。
     */
    private class DockState(
        private val scope: CoroutineScope,
        private val settleSpec: FiniteAnimationSpec<Float>,
    ) {
        var dockProgress by mutableFloatStateOf(0f)
        var dragOffset by mutableFloatStateOf(0f)
        var expanded by mutableStateOf(false)
            private set
        private var settling: Job? = null

        // 拖动直接写位置，只有松手才启动一次吸附。再按下从当前位置接手，不与旧动画抢写。
        fun interrupt() {
            settling?.cancel()
            settling = null
        }

        fun settle(expanded: Boolean) {
            interrupt()
            this.expanded = expanded
            val target = if (expanded) 1f else 0f
            val start = dockProgress
            val offset = dragOffset
            if (target == start && offset == 0f) return
            settling =
                scope.launch {
                    animate(0f, 1f, animationSpec = settleSpec) { value, _ ->
                        // spring 允许轻微过冲，圆角、内边距和拖动基准只接受有效停靠范围。
                        val fraction = value.coerceIn(0f, 1f)
                        dockProgress = start + (target - start) * fraction
                        dragOffset = offset * (1f - fraction)
                    }
                }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    @Suppress("FunctionName")
    private fun SheetPanel(
        visibility: () -> Float,
        spec: PageSpec,
        compact: Boolean,
        dock: DockState,
        safeTopPx: Int,
        onDismissRequest: () -> Unit,
        invoke: (ComposeCodaSheet.() -> Unit) -> Unit,
    ) {
        val density = LocalDensity.current
        val pageSlide = CodaMotion.fastSpatialSpec<IntOffset>()
        val pageResize = CodaMotion.defaultSpatialSpec<IntSize>()
        val pageFade = CodaMotion.fastEffectsSpec<Float>()
        val pageDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1

        fun dp(v: Float): Float = v * density.density
        val cornerBaseDp = dimensionResource(R.dimen.corner_panel).value
        val insetH = dimensionResource(R.dimen.content_padding_h)
        val flingThreshold =
            remember(activity) {
                ViewConfiguration.get(activity).scaledMinimumFlingVelocity.toFloat()
            }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val fullPx = constraints.maxHeight.toFloat()
            val cardPx = fullPx * HALF_RATIO
            val minPx = cardPx * 0.42f
            val spanPx = (fullPx - cardPx).coerceAtLeast(1f)
            val fullDp = fullPx / density.density
            // IME/分屏后可用高度很小时，半屏/紧凑卡片都会把正文压成零高；
            // 直接切换为全高面板，正文继续滚动且至少能显示一项输入。
            val usableDp = (fullPx - safeTopPx) / density.density
            val shortScreen = usableDp < 500f * density.fontScale.coerceAtLeast(1f) || maxWidth < 320.dp
            val layoutCompact = compact && !shortScreen
            val dockProgress = dock.dockProgress
            val visualDockProgress = if (shortScreen) 1f else dockProgress
            val shape =
                RoundedCornerShape(panelCornerDp(cornerBaseDp, visualDockProgress, layoutCompact))
            val gapDp = panelGapDp(visualDockProgress, layoutCompact)
            val topSafeDp = with(density) { (safeTopPx + dp(4f)).toDp() }
            // 拖拽挂把手区（把手行 + 头部操作行），与旧 CodaSheet 的 dragArea 一致。
            val dragModifier =
                Modifier.pointerInput(compact, shortScreen, fullPx, cardPx) {
                    var dragY = 0f
                    var startTrans = 0f
                    var startH = 0f
                    var lastH = 0f
                    var prevRawY = 0f
                    var prevAt = 0L
                    var lastRawY = 0f
                    var lastMoveAt = 0L
                    detectVerticalDragGestures(
                        onDragStart = {
                            dock.interrupt()
                            dragY = 0f
                            startTrans = dock.dragOffset
                            startH = if (compact || shortScreen) 0f else cardPx + spanPx * dock.dockProgress - startTrans
                            lastH = startH
                            val now = SystemClock.uptimeMillis()
                            prevRawY = 0f
                            prevAt = now
                            lastRawY = 0f
                            lastMoveAt = now
                        },
                        onVerticalDrag = { change, amount ->
                            change.consume()
                            // 面板本身会随手指移动，不能把新旧两帧的局部 y 直接相减。
                            dragY += amount
                            if (compact || shortScreen) {
                                // 紧凑模式：仅向下拖（关），向上阻尼。
                                var t = startTrans + dragY
                                if (t < 0f) t = t * 0.3f
                                dock.dragOffset = t
                            } else {
                                // 常规模式：直接调整高度（上拖变大、下拖变小），越界阻尼。
                                var h = startH - dragY
                                if (h > fullPx) h = fullPx + ((h - fullPx) * 0.35f)
                                if (h < minPx) h = minPx
                                lastH = h
                                dock.dockProgress = ((h - cardPx) / spanPx).coerceIn(0f, 1f)
                                // 低于卡片态后保持内容高度，继续跟手下移，松手仍按原高度阈值判断。
                                dock.dragOffset = (cardPx - h).coerceAtLeast(0f)
                            }
                            val now = SystemClock.uptimeMillis()
                            prevRawY = lastRawY
                            prevAt = lastMoveAt
                            lastRawY = dragY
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
                            if (compact || shortScreen) {
                                if (compactShouldDismiss(dock.dragOffset, flingDown, ::dp)) {
                                    onDismissRequest()
                                } else {
                                    dock.settle(expanded = false)
                                }
                            } else {
                                when (dockTarget(lastH, cardPx, fullPx, flingUp, flingDown, ::dp)) {
                                    -1 -> onDismissRequest()
                                    1 -> dock.settle(expanded = true)
                                    else -> dock.settle(expanded = false)
                                }
                            }
                        },
                        onDragCancel = {
                            dock.settle(expanded = !compact && lastH > cardPx + spanPx * 0.5f)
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
                        .semantics {
                            if (!spec.title.isNullOrBlank()) paneTitle = spec.title
                        }
                        // 面板空白处也要吃掉点击：Compose 命中测试会把落在非交互区域的点击
                        // 透传给下层同级 Scrim 的 clickable，点卡片正文就把整张卡片关了（OCR high）。
                        .pointerInput(Unit) { detectTapGestures { } }
                        .then(
                            if (layoutCompact) {
                                Modifier.heightIn(max = compactMaxHeightDp(fullDp))
                            } else {
                                Modifier.height(panelHeightDp(fullDp, visualDockProgress, compact = false))
                            },
                        ).graphicsLayer {
                            // 取实测面板高度，全屏退出也能完全滑出，紧凑卡片不再从半屏外飞入。
                            val offset = dock.dragOffset
                            translationY = offset + (1f - visibility()) * (size.height + gapDp.toPx() - offset)
                        },
                shape = shape,
                color = BottomSheetDefaults.ContainerColor,
                shadowElevation = BottomSheetDefaults.Elevation * (1f - visualDockProgress),
            ) {
                // 短屏只有一个有界滚动区，连标题、操作与页脚一起滚动；否则固定区域会先
                // 吃光高度，正文的 weight(1f) 只能分到 0。切换时保持正文在同一个组合位置。
                val panelModifier =
                    when {
                        shortScreen -> {
                            // 滚动区在 AnimatedContent 外，单独按页隔离滚动位置，同页刷新时保留。
                            val scroll = key(spec.navKey) { rememberScrollState() }
                            Modifier.fillMaxSize().padding(top = topSafeDp).verticalScroll(scroll)
                        }

                        layoutCompact -> {
                            Modifier.fillMaxWidth()
                        }

                        else -> {
                            Modifier.fillMaxSize()
                        }
                    }
                Column(panelModifier) {
                    // 拖拽区：把手行 + 可选头部操作行。
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(if (shortScreen) Modifier else dragModifier)
                                .padding(top = if (compact || shortScreen) 0.dp else topSafeDp * visualDockProgress),
                    ) {
                        Box(if (shortScreen) dragModifier else Modifier) {
                            SheetHandle(compact || shortScreen, dock, onDismissRequest)
                        }
                        if (!spec.headerActionText.isNullOrEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = insetH),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    enabled = visibleState.value,
                                    modifier = Modifier.heightIn(min = dimensionResource(R.dimen.touch_min)),
                                    onClick = { invoke { spec.headerActionBlock?.invoke(this) } },
                                ) {
                                    Text(spec.headerActionText, textAlign = TextAlign.Center)
                                }
                            }
                        }
                    }
                    // 内容滚动区：标题/副标题 + 调用方内容（换页时整体淡出淡入）。
                    val contentModifier =
                        if (shortScreen) Modifier.fillMaxWidth() else Modifier.weight(1f, fill = !layoutCompact).fillMaxWidth()
                    AnimatedContent(
                        targetState = spec,
                        // 只有 navigate 换页（navKey 变）才播淡出淡入；refreshContent/title()
                        // 等原地更新字段时直接更新内容，不闪一次换页过渡。
                        contentKey = { it.navKey },
                        transitionSpec = {
                            val enter = fadeIn(pageFade) + slideInHorizontally(pageSlide) { pageDirection * it / 14 }
                            val exit = fadeOut(pageFade) + slideOutHorizontally(pageSlide) { -pageDirection * it / 14 }
                            (enter togetherWith exit).using(SizeTransform { _, _ -> pageResize })
                        },
                        label = "sheetPage",
                        modifier = contentModifier,
                    ) { page ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .then(if (shortScreen) Modifier else Modifier.verticalScroll(rememberScrollState()))
                                    .padding(start = insetH, end = insetH, bottom = 20.dp),
                        ) {
                            if (!page.title.isNullOrEmpty()) {
                                Text(
                                    text = page.title,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.semantics { heading() },
                                )
                            }
                            if (!page.subtitle.isNullOrEmpty()) {
                                Text(
                                    text = page.subtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                                )
                            }
                            page.contentBlock?.invoke(this)
                        }
                    }
                    // 页脚按钮（可选：单主按钮，或 副+主 双按钮）
                    if (spec.primaryText != null || spec.secondaryText != null) {
                        val footerModifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(start = insetH, end = insetH, top = 8.dp, bottom = 24.dp)
                        if (shortScreen) {
                            // 短屏/IME 下按钮文本不能再被两列各自压缩；垂直堆叠并保留触摸高度。
                            Column(modifier = footerModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (spec.secondaryText != null) {
                                    SheetFooterButton(
                                        label = spec.secondaryText,
                                        filled = false,
                                        onClick = { invoke { spec.secondaryBlock?.invoke(this) } },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                if (spec.primaryText != null) {
                                    SheetFooterButton(
                                        label = spec.primaryText,
                                        filled = true,
                                        onClick = { invoke { spec.primaryBlock?.invoke(this) } },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        } else {
                            Row(
                                modifier = footerModifier,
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
    }

    /** 视觉把手保留 M3 尺寸；扩大命中区，并给无法拖动的用户提供等价操作。 */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    @Suppress("FunctionName")
    private fun SheetHandle(
        compact: Boolean,
        dock: DockState,
        onDismissRequest: () -> Unit,
    ) {
        val expanded = dock.expanded
        val label = stringResource(R.string.sheet_handle)
        val toggleLabel = stringResource(if (expanded) R.string.sheet_collapse else R.string.sheet_expand)
        val closeLabel = stringResource(R.string.sheet_close)
        val toggle = { dock.settle(expanded = !dock.expanded) }
        val requestToggle = {
            toggle()
            true
        }
        val action =
            if (compact) {
                Modifier
            } else {
                Modifier.clickable(enabled = visibleState.value, role = Role.Button, onClickLabel = toggleLabel, onClick = toggle)
            }
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                modifier =
                    Modifier
                        .widthIn(min = 72.dp)
                        .heightIn(min = dimensionResource(R.dimen.touch_min))
                        .clip(CircleShape)
                        .then(action)
                        .semantics(mergeDescendants = true) {
                            contentDescription = label
                            dismissAction(closeLabel) {
                                onDismissRequest()
                                true
                            }
                            if (!compact) {
                                if (expanded) {
                                    collapse(toggleLabel, requestToggle)
                                } else {
                                    expand(toggleLabel, requestToggle)
                                }
                            }
                        },
                contentAlignment = Alignment.Center,
            ) {
                // 外层已经有名称和操作，避免再读一遍 M3 装饰条的默认描述。
                BottomSheetDefaults.DragHandle(modifier = Modifier.clearAndSetSemantics { })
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
        // 最小高度而非固定高度：系统字体放大或窄屏换行时按钮可以随标签长高。
        val button = modifier.heightIn(min = dimensionResource(R.dimen.touch_min))
        if (filled) {
            Button(onClick = onClick, enabled = visibleState.value, modifier = button) {
                Text(label, textAlign = TextAlign.Center)
            }
        } else {
            OutlinedButton(onClick = onClick, enabled = visibleState.value, modifier = button) {
                Text(label, textAlign = TextAlign.Center)
            }
        }
    }
}
