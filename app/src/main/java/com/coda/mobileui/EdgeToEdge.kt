package com.coda.mobileui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.OnApplyWindowInsetsListener
import com.coda.mobileui.core.AppLog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 全面屏（edge-to-edge）适配：内容延伸到系统栏区域；
 * 状态栏默认隐藏（沉浸式），从顶部下滑可临时呼出。
 */
fun AppCompatActivity.setupEdgeToEdge() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val controller = WindowInsetsControllerCompat(window, window.decorView)
    val isNight =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    controller.isAppearanceLightStatusBars = !isNight
    controller.isAppearanceLightNavigationBars = !isNight
    controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller.hide(WindowInsetsCompat.Type.statusBars())
    // 部分设备在窗口完全附着前会忽略 hide，补一次调用。
    window.decorView.post {
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
    }
}

/** 顶部组件内边距：系统栏与刘海/挖孔区域取并集（保证组件可达）。 */
fun View.applyTopSystemBarInset() {
    addInsetSpec(InsetSpec("applyTopSystemBarInset", trackTop = true))
}

/** 顶部 + 底部组件内边距：系统栏与刘海/挖孔区域取并集。 */
fun View.applySystemBarsInset() {
    addInsetSpec(
        InsetSpec("applySystemBarsInset", trackTop = true, trackBottom = true),
    )
}

/**
 * 一个 helper 在 View 上登记的 inset 需求：自己关心哪些方向。
 *
 * 拆成登记而不是各装各的监听器，是因为 View 上只有一个 inset 监听器，
 * 后装的会直接顶掉先装的：之前同一 View 先 applyTopSystemBarInset 再
 * applyBottomInsetWithIme，顶部避让就被静默丢弃了。
 *
 * 这里**不**存基线：基线只由 [basePads] 一处持有，每次分发现取。
 * 早先把 BasePad 抄进登记项，导致 [resnapshotSafeInsetBaseline] 改的
 * basePads 与分发实际读的那份副本不是同一个对象——重新快照后下一次分发
 * 仍按旧基线回退（OCR #907 回归）。
 *
 * @param key 登记者的标识：同一 View 重复调用同一 helper 时按 key
 *   替换而不是追加，重入（onResume/重绑定）天然幂等，也不需要封顶。
 */
private class InsetSpec(
    val key: String,
    val trackTop: Boolean = false,
    val trackBottom: Boolean = false,
    /** 关心输入法高度时，底部取系统栏与键盘的较大者。 */
    val trackIme: Boolean = false,
    /** 顶部在系统栏/挖孔之外再垫的高度（抽屉用），仅 trackTop 时生效。 */
    val topGapPx: Int = 0,
)

/** 每个 View 登记过的 inset 需求（按 helper 的 key）；登记时（重新）装上合成的监听器。 */
private val insetSpecs = WeakHashMap<View, LinkedHashMap<String, InsetSpec>>()

/**
 * 登记一份 inset 需求；本文件所有 helper 都经由它装监听器。
 *
 * 监听器只有一个，每次分发按登记综合出各方向的避让值再一次性设 padding：
 * 同一方向被多个 helper 关心时，以最后登记者为准——它们本来就是同方向的
 * 两种用法（如顶部避让与抽屉），语义是覆盖而不是叠加，不会重复累加。
 *
 * 只统一本文件内的监听器。外部直接用 ViewCompat 装的监听器（如 CodaSheet
 * 对自己 rootView 的处理）拿不到旧实例（androidx 没有读取旧监听器的 API），
 * 仍会被这里覆盖——那类 View 只能约定与这几个 helper 互斥使用。
 */
private fun View.addInsetSpec(spec: InsetSpec) {
    val specs = insetSpecs.getOrPut(this) { LinkedHashMap() }
    specs[spec.key] = spec
    // 登记时就快照基线（而不是等第一次分发）：登记之后、首次分发之前改的 padding
    // 同样属于「XML 原值」，晚取会把避让量算进基线。已在 basePads 里的不覆盖，
    // 重复登记（onResume/重绑定）因此不会刷新基线。
    basePad()
    // 每次登记都（重）装监听器，不要用 first 只装一次：外部代码（如 CodaSheet）
    // 可能已用 ViewCompat 把本 View 的监听器换掉，继续沿用 first 门控的话
    // 后续登记只会记账 + requestApplyInsets，装着的外部监听器不会应用 padding，
    // 登记从此静默失效。合成监听器无状态（每次分发都从 insetSpecs 现读），重装零成本。
    ViewCompat.setOnApplyWindowInsetsListener(
        this,
        object : OnApplyWindowInsetsListener {
            override fun onApplyWindowInsets(
                view: View,
                insets: WindowInsetsCompat,
            ): WindowInsetsCompat {
                val registered = insetSpecs[view] ?: return insets
                val bars =
                    insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or
                            WindowInsetsCompat.Type.displayCutout(),
                    )
                // 只有输入法真的可见时才用它的高度：部分设备键盘收起后仍返回上一次
                // 的 ime 高度，叠加后输入栏会一直悬在屏幕上方，底部间距与其它页面
                // 不一致（#1002）。
                val imeBottom =
                    EdgeToEdge.imeBottom(
                        visible = insets.isVisible(WindowInsetsCompat.Type.ime()),
                        bottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                    )
                var wantTop = false
                var wantBottom = false
                var wantIme = false
                var topGap = 0
                for (entry in registered.values) {
                    if (entry.trackTop) {
                        wantTop = true
                        topGap = entry.topGapPx
                    }
                    if (entry.trackBottom) wantBottom = true
                    if (entry.trackIme) wantIme = true
                }
                // 基线每次分发都从 basePads 现取，不抄进登记项：resnapshot/clear
                // 改的就是这一份，抄一份副本会让那两个 API 对监听器那套 helper 失效。
                val b = view.basePad()
                val top = if (wantTop) view.topInset(bars.top) + topGap else 0
                val bottom =
                    when {
                        wantIme -> maxOf(view.bottomInset(bars.bottom), imeBottom)
                        wantBottom -> view.bottomInset(bars.bottom)
                        else -> 0
                    }
                view.padRelative(b, top, bottom)
                return insets
            }
        },
    )
    // 每次登记都申请一次分发：View 已
    // attached/laid out 时（onResume、复用项、抽屉后补 applyDrawerInset 等）
    // 不会再有新的 inset 分发，后登记的需求（gap、新方向）不加这个就不会生效。
    ViewCompat.requestApplyInsets(this)
}

/**
 * 顶部避让高度兜底：沉浸式下（setupEdgeToEdge 隐藏了状态栏） insets 常返回 0，
 * 此时改用资源里的状态栏高度与挖孔比较（topSafeInsetPx 同一套口径），
 * 避免组件顶到屏幕最上面、被挖孔/胶囊压住。
 */
private fun View.topInset(reported: Int): Int {
    if (reported > 0) return reported
    val activity = context.findHostActivity() ?: return context.topSafeInsetPx()
    // 挖孔高度随方向变（顶部挖孔转横屏后 safeInsetTop 归 0），缓存键必须带上
    // orientation；部分页面自己处理 configChanges（不重建 Activity），不键入方向
    // 的话转屏后会一直沿用竖屏的兜底值，顶部多出一条空白。
    val orientation = activity.resources.configuration.orientation
    return topInsetFallbackCache.getOrPut(activity to orientation) { activity.topSafeInsetPx() }
}

/**
 * 顶部避让兜底的解析缓存（键是宿主 Activity + 屏幕方向）。
 *
 * topSafeInsetPx 要沿 ContextWrapper 链找 Activity，API 28+ 还要读
 * decorView.rootWindowInsets.displayCutout；沉浸式下 insets 报 0，这套兜底
 * 在列表里逐项、每次 inset 分发都要走一遍，所以按（Activity, 方向）缓存。
 * 方向进键的原因：挖孔是方向相关的（竖屏顶部挖孔转横屏后 safeInsetTop
 * 归 0），而且有些 Activity 声明 configChanges 自己处理转屏、实例不重建。
 */
private val topInsetFallbackCache = WeakHashMap<Pair<Activity, Int>, Int>()

/**
 * 底部避让高度兜底：与 [topInset] 同一套口径。个别设备/过渡态下 WindowInsets
 * 的导航栏高度会报 0，这时改用资源里的导航栏高度（bottomSafeInsetPx），
 * 避免内容压到屏幕最下面、被导航栏遮住。
 */
private fun View.bottomInset(reported: Int): Int = if (reported > 0) reported else context.bottomSafeInsetPx()

/**
 * 顶部避让高度：系统状态栏与刘海/挖孔取较大者。
 *
 * 沉浸式下 WindowInsets 常常返回 0（项目里踩过这个坑），所以这里不依赖 insets，
 * 直接用资源里的状态栏高度再和挖孔比较，与聊天页顶栏用的是同一套口径。
 */
fun Context.topSafeInsetPx(): Int {
    val statusBar =
        SystemBarDimens.statusBarHeight?.let {
            resources.getDimensionPixelSize(it)
        } ?: dpPx(26)
    val cutout =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 页面拿到的 Context 常被主题包装过（ContextThemeWrapper 等），
            // 直接 `as? Activity` 会失败，刘海避让就悄悄退回状态栏高度
            findHostActivity()
                ?.window
                ?.decorView
                ?.rootWindowInsets
                ?.displayCutout
                ?.safeInsetTop ?: 0
        } else {
            0
        }
    return maxOf(statusBar, cutout)
}

/** 沿 ContextWrapper 链往上找宿主 Activity；找不到返回 null。 */
internal fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/** 底部避让高度：系统导航栏高度；取不到时用 24dp 兜底。 */
fun Context.bottomSafeInsetPx(): Int =
    SystemBarDimens.navigationBarHeight?.let {
        resources.getDimensionPixelSize(it)
    } ?: dpPx(24)

private fun Context.dpPx(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

/**
 * 系统栏尺寸资源 id 的解析结果缓存。
 *
 * `Resources.getIdentifier()` 是反射查找，比常规资源访问慢一个量级；
 * 而避让高度在每个 View 应用内边距时都要取一次（列表项里就是逐项取），
 * 所以 id 只解析一次，之后全走普通的 getDimensionPixelSize。
 */
private object SystemBarDimens {
    val statusBarHeight: Int? =
        try {
            val id = Resources.getSystem().getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) id else null
        } catch (t: Throwable) {
            // 反射查找在部分 ROM 上会抛（资源被裁剪/改名）：回退到无避让，但要留痕，
            // 否则「状态栏没避让」无从判断是系统没给还是这里吞了（OCR detekt）。
            AppLog.w("EdgeToEdge", "读取状态栏高度失败: ${t.message}")
            null
        }

    val navigationBarHeight: Int? =
        try {
            val id = Resources.getSystem().getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) id else null
        } catch (t: Throwable) {
            AppLog.w("EdgeToEdge", "读取导航栏高度失败: ${t.message}")
            null
        }
}

/**
 * 给一个顶部组件加状态栏避让：把原有内边距整体下移一个安全区高度。
 *
 * 与 applyTopSystemBarInset 的区别是它不依赖 WindowInsets —— 沉浸式下那套会拿到 0，
 * 于是组件直接顶到屏幕最上面、被状态栏或挖孔压住。
 *
 * 与监听器那套 helper 共用 basePads 基线：同一 View 两套机制混用时，
 * 后写入的一方（监听器分发或这里的覆盖计算）整体生效，避让值不会叠加。
 * 重复调用天然幂等：基线不含已加的避让，直接叠加目标值即可。
 *
 * 注意基线只在首次见到该 View 时快照、之后不刷新：登记之后代码再改这个
 * View 的 padding，会被下一次避让计算回退成基线值——这类调用方需要在改完
 * padding 后调用 [resnapshotSafeInsetBaseline]（重复调用本 helper 不会刷新基线）。
 */
fun View.padForTopSafeInset() {
    val extra = context.topSafeInsetPx()
    val base = basePad()
    // 两轴都取基线：不经手的轴也用快照值，避免混入当前 padding ——
    // 否则上次避让写入的值会被当成「当前值」平移进结果，语义随调用顺序漂移。
    padRelative(base, extra, 0)
}

/** 给一个底部组件加导航栏避让。 */
fun View.padForBottomSafeInset() {
    val extra = context.bottomSafeInsetPx()
    val base = basePad()
    // 与 padForTopSafeInset 一致：两轴都取基线，结果与调用顺序无关。
    padRelative(base, 0, extra)
}

/**
 * 安全区内边距的纯计算部分。
 *
 * 单独拆出来是因为它是这条链路上唯一能脱离 View 验证的一环：之前直接写
 * `paddingTop + extra`，页面每次重建都调用一次，内边距就一路累加。
 */
internal object EdgeToEdge {
    /** 在已加过 [previouslyAdded] 的内边距上，改设成 [extra]。 */
    fun toppedPadding(
        current: Int,
        previouslyAdded: Int,
        extra: Int,
    ): Int = current - previouslyAdded + extra

    /**
     * 输入法占用的底部高度：只有键盘真的可见时才计入。
     *
     * 部分设备在键盘收起后仍返回上一次的 ime 高度，直接叠加会让输入栏一直
     * 悬在屏幕上方，底部间距与其它页面不一致（#1002）。
     */
    fun imeBottom(
        visible: Boolean,
        bottom: Int,
    ): Int = if (visible) bottom else 0

    /**
     * 调试自检：某一轴的 padding 是否仍等于「基线 + 上次写入的避让」。
     *
     * 不相等说明有调用方在登记之后直接改了 padding 却没调
     * [resnapshotSafeInsetBaseline]，下一次分发会把它静默回退成基线（OCR #907）。
     * 单独抽成纯函数是为了能在 JVM 上直接断言这条判定，不必造一个真 View。
     */
    fun paddingMatchesBaseline(
        base: Int,
        applied: Int,
        current: Int,
    ): Boolean = current == base + applied
}

/**
 * 记录 View 的原始（XML 声明的）四向内边距，只在第一次见到该 View 时快照。
 * inset 监听器每次分发都在基线上叠加安全区，而不是覆盖当前 padding：
 * 直接 setPadding(bars.top) 会把 XML 的 paddingTop=12dp 静默丢掉，
 * 后续代码加的 padding 也会被下一次分发清掉。
 *
 * 已知约束：快照之后任何对 padding 的修改都会在下次分发被回退成基线值。
 * 需要改 padding 的调用方（适配器复用、展开/收起动画）在改完后调用
 * [resnapshotSafeInsetBaseline]，或先用 [clearSafeInsetBaseline] 清掉再改。
 */
private data class BasePad(
    val top: Int,
    val right: Int,
    val bottom: Int,
    val start: Int,
    val end: Int,
)

private val basePads = WeakHashMap<View, BasePad>()
private fun View.basePad(): BasePad =
    basePads.getOrPut(this) { BasePad(paddingTop, paddingRight, paddingBottom, paddingStart, paddingEnd) }

/** 最近一次由本文件写进 View 的避让量（top, bottom），仅用于调试期核对基线是否过期。 */
private val appliedInsets = WeakHashMap<View, Pair<Int, Int>>()

/**
 * 调试期自检：当前 padding 应当等于「基线 + 上次写入的避让」。
 *
 * 不相等说明有调用方在登记之后直接改了 padding 却没调
 * [resnapshotSafeInsetBaseline]，下一次分发就会把它静默回退（OCR #907 的原始症状）。
 * 这里只报告、不改变行为：生产包里这段整个不编译进日志，避免给每次分发加开销。
 */
private fun View.warnIfPaddingDrifted(base: BasePad) {
    if (!BuildConfig.DEBUG) return
    val (appliedTop, appliedBottom) = appliedInsets[this] ?: (0 to 0)
    val topOk = EdgeToEdge.paddingMatchesBaseline(base.top, appliedTop, paddingTop)
    val bottomOk = EdgeToEdge.paddingMatchesBaseline(base.bottom, appliedBottom, paddingBottom)
    if (topOk && bottomOk) return
    AppLog.w(
        "EdgeToEdge",
        "内边距在登记后被改动且未重新快照：期望 top=${base.top + appliedTop} bottom=${base.bottom + appliedBottom}，" +
            "实际 top=$paddingTop bottom=$paddingBottom，本次将按基线重设；" +
            "调用方应在改完 padding 后调用 resnapshotSafeInsetBaseline()",
    )
}

/**
 * 重新快照这个 View 的「原始」内边距（OCR #907）。
 *
 * 基线默认只在首次登记时取一次，之后任何对 padding 的修改都会在下次 inset 分发时
 * 被回退——适配器复用的列表项、展开/收起动画这类确实会改 padding 的调用方，
 * 必须在改完之后调用本方法，让新的 padding 成为基线。
 *
 * 快照取的是**当前** padding，所以调用前要保证当前值不含避让量：先调用
 * [clearSafeInsetBaseline] 再改 padding，或直接在本 View 的 padding 被重置为
 * XML 值之后调用。本方法同时把「已写入避让」清零，与新基线对齐，
 * 下一次分发会重新叠加安全区。
 */
fun View.resnapshotSafeInsetBaseline() {
    basePads[this] = BasePad(paddingTop, paddingRight, paddingBottom, paddingStart, paddingEnd)
    appliedInsets.remove(this)
}

/** 丢掉这个 View 的基线快照，下次避让计算会重新按当时的 padding 取基线。 */
fun View.clearSafeInsetBaseline() {
    basePads.remove(this)
    appliedInsets.remove(this)
}

/** 在基线 padding 上叠加安全区；用相对方向 API 保住 RTL 解析。 */
private fun View.padRelative(base: BasePad, top: Int, bottom: Int) {
    warnIfPaddingDrifted(base)
    setPaddingRelative(base.start, base.top + top, base.end, base.bottom + bottom)
    appliedInsets[this] = top to bottom
}

/** 底部内边距：取系统栏与输入法（键盘）的较大者，并叠加原有底部间距。 */
fun View.applyBottomInsetWithIme() {
    addInsetSpec(
        InsetSpec("applyBottomInsetWithIme", trackBottom = true, trackIme = true),
    )
}

/** 抽屉内边距：顶部在系统栏/挖孔区域之外再留出 gap，底部跟随系统栏。 */
fun View.applyDrawerInset(topGapDp: Int) {
    val gap = (topGapDp * resources.displayMetrics.density).roundToInt()
    addInsetSpec(
        InsetSpec("applyDrawerInset", trackTop = true, trackBottom = true, topGapPx = gap),
    )
}
