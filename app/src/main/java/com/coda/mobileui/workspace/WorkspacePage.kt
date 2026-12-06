package com.coda.mobileui.workspace

import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.coda.mobileui.CodaSheet
import com.coda.mobileui.R
import com.coda.mobileui.core.AppLog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.shape.ShapeAppearanceModel
import org.json.JSONObject
import kotlin.math.roundToInt

/** 布局宽度常量。 */
internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

/** 布局高度常量。 */
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** 依次加入一组视图，省掉调用点里的循环。 */
internal fun LinearLayout.addViews(views: List<View>) {
    for (view in views) addView(view)
}

/**
 * 操作区是否改成竖排（#1005）。
 *
 * 双栏成为默认布局后，手机每栏只有半屏；两个带图标的动作横排会把文字压成省略号，
 * 看不出是「新建文件」还是「新建文件夹」。宽度不足时竖排，各自占满一行。
 */
internal fun actionAreaStacks(
    availablePx: Int,
    stackBelowPx: Int,
): Boolean = availablePx in 1 until stackBelowPx

/**
 * 标签页内容的公共基类。
 *
 * 页面自己负责搭视图与刷新数据，容器只负责装配、切换与状态存取。
 */
abstract class WorkspacePage(
    protected val host: WorkspaceActivity,
) {
    /** 种类标识，与 [WorkspaceTabs] 里的常量对应。 */
    abstract val kind: String

    /** 标签栏上的名称。 */
    abstract val title: String

    val view: View by lazy { build() }

    protected abstract fun build(): View

    /** 标签页被切到前台。 */
    open fun onShown() {}

    /** 标签页被切到后台，视图仍在内存里。 */
    open fun onHidden() {}

    /** 标签页被关闭，资源在此释放。 */
    open fun onClosed() {}

    /** 返回键是否已被本页消费。 */
    open fun onBack(): Boolean = false

    /** 标签栏上的副标题，例如当前目录或当前分支。 */
    open fun subtitle(): String? = null

    /** 落盘的状态，切回时用于还原。 */
    open fun saveState(): JSONObject = JSONObject()

    /** 页面级菜单项，由容器弹出。 */
    open fun menuItems(): List<String> = emptyList()

    open fun onMenuItem(label: String) {}

    // ------------------------------------------------------------ 视图工具

    /**
     * dp 转 px。
     *
     * 直接 toInt() 会把不足 1dp 的值截成 0（例如 0.7dp 的分隔线在 mdpi 上直接消失），
     * 所以先四舍五入，正数再兜一个 1px 下限。
     */
    protected fun dp(value: Float): Int {
        val px = (value * host.resources.displayMetrics.density).roundToInt()
        return if (value > 0f) px.coerceAtLeast(1) else px
    }

    protected fun color(attr: Int): Int {
        val value = TypedValue()
        if (host.theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return androidx.core.content.ContextCompat
                    .getColor(host, value.resourceId)
            }
            // 解析出来的也可能是维度/浮点等非颜色属性，直接当 ARGB 用会得到无意义的颜色。
            if (value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data
            }
            AppLog.w("WorkspacePage", "主题属性不是颜色值，改用系统主题色兜底：${attrName(attr)}")
        } else {
            AppLog.w("WorkspacePage", "主题里解析不到属性，改用系统主题色兜底：${attrName(attr)}")
        }
        return fallbackColor(attr)
    }

    /**
     * 属性解析失败时的兜底色。
     *
     * 原先写死 0xFF808080：深色主题下偏暗、浅色主题下又和调色板对不上。这里按属性性质
     * 取系统主题色（表面类用 colorBackground，文字/描边类用 textColorPrimary），都随主题走；
     * 系统主题色也取不到时才退回中灰。
     */
    private fun fallbackColor(attr: Int): Int {
        val surfaceLike =
            attr == com.google.android.material.R.attr.colorSurface ||
                attr == com.google.android.material.R.attr.colorSurfaceContainerLow
        val systemAttr = if (surfaceLike) android.R.attr.colorBackground else android.R.attr.textColorPrimary
        val value = TypedValue()
        if (host.theme.resolveAttribute(systemAttr, value, true)) {
            if (value.resourceId != 0) {
                return androidx.core.content.ContextCompat
                    .getColor(host, value.resourceId)
            }
            if (value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data
            }
        }
        return 0xFF808080.toInt()
    }

    /** 属性名；日志里比一串 0x 数字更好定位。 */
    private fun attrName(attr: Int): String =
        runCatching { host.resources.getResourceName(attr) }.getOrDefault("0x${Integer.toHexString(attr)}")

    // 主题色只解析一次：长列表每行都要取色，逐次 resolveAttribute 会重复分配 TypedValue（OCR r1）。

    protected val surface: Int by lazy { color(com.google.android.material.R.attr.colorSurface) }

    protected val onSurface: Int by lazy { color(com.google.android.material.R.attr.colorOnSurface) }

    protected val onSurfaceVariant: Int by lazy { color(com.google.android.material.R.attr.colorOnSurfaceVariant) }

    protected val primary: Int by lazy { color(androidx.appcompat.R.attr.colorPrimary) }

    /** 卡片底色：与设置页卡片同一档。 */
    protected val surfaceContainerLow: Int by lazy { color(com.google.android.material.R.attr.colorSurfaceContainerLow) }

    protected val outline: Int by lazy { color(com.google.android.material.R.attr.colorOutlineVariant) }

    protected fun column(): LinearLayout =
        LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(MATCH, WRAP)
        }

    protected fun scrolling(): android.widget.ScrollView =
        android.widget.ScrollView(host).apply {
            isFillViewport = true
            layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
            setBackgroundColor(surface)
            addView(column(), ViewGroup.LayoutParams(MATCH, WRAP))
        }

    /**
     * 取出 [scrolling] 建好的内容列。
     *
     * 契约是「ScrollView 由 scrolling() 生成、第 0 个子 View 是 LinearLayout」。
     * 盲目强转会在违约时抛出 ClassCastException，堆栈落在本方法里、看不到真正的调用方（#577）。
     */
    protected fun scrollColumn(scroll: android.widget.ScrollView): LinearLayout {
        val first = scroll.getChildAt(0)
        check(first is LinearLayout) {
            val actual = first?.javaClass?.simpleName ?: "空"
            "scrollColumn 需要 scrolling() 建出的 ScrollView（首个子 View 必须是 LinearLayout），实际是 $actual"
        }
        return first
    }

    protected fun label(
        text: String,
        size: Float,
        tint: Int,
        topPadding: Int = 0,
    ): TextView =
        TextView(host).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(tint)
            if (topPadding > 0) setPadding(dp(16f), dp(topPadding.toFloat()), dp(16f), 0)
        }

    protected fun sectionHeader(text: String): TextView =
        label(text, 13f, onSurfaceVariant, 20).apply {
            letterSpacing = 0.06f
            setPadding(dp(16f), dp(20f), dp(16f), dp(6f))
        }

    /** 一行可点的条目：图标、标题、副标题、尾部文字、点击与长按。 */
    protected fun listRow(
        iconRes: Int?,
        titleText: String,
        subtitleText: String? = null,
        trailing: String? = null,
        minHeightDp: Int = 48,
        longClick: (() -> Unit)? = null,
        click: (() -> Unit)? = null,
    ): LinearLayout =
        buildRow(
            iconRes = iconRes,
            titleText = titleText,
            subtitleText = subtitleText,
            trailing = trailing,
            minHeightDp = minHeightDp,
            verticalPadDp = 10f,
            titleSp = 15f,
            subtitleSp = 12f,
            trailingSp = 12f,
            subtitleEllipsize = android.text.TextUtils.TruncateAt.END,
            click = click,
            longClick = longClick,
        )

    /**
     * 行构建的唯一实现。
     *
     * cardRow 与 listRow 原本各写一套装配逻辑，尺寸、内边距与省略模式各自漂移，
     * 改一处忘另一处就会让两种行样式不一致（#578）。差异全部作为参数传入。
     */
    private fun buildRow(
        iconRes: Int?,
        titleText: String,
        subtitleText: String?,
        trailing: String?,
        minHeightDp: Int,
        verticalPadDp: Float,
        titleSp: Float,
        subtitleSp: Float,
        trailingSp: Float,
        subtitleEllipsize: android.text.TextUtils.TruncateAt,
        click: (() -> Unit)?,
        longClick: (() -> Unit)?,
    ): LinearLayout {
        val row =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16f), dp(verticalPadDp), dp(16f), dp(verticalPadDp))
                minimumHeight = dp(minHeightDp.toFloat())
            }
        if (iconRes != null) {
            row.addView(
                ImageView(host).apply {
                    setImageResource(iconRes)
                    setColorFilter(onSurfaceVariant)
                    val size = dp(20f)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(14f) }
                },
            )
        }
        val texts =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            }
        texts.addView(
            TextView(host).apply {
                text = titleText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            },
        )
        if (!subtitleText.isNullOrEmpty()) {
            texts.addView(
                TextView(host).apply {
                    text = subtitleText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleSp)
                    setTextColor(onSurfaceVariant)
                    setPadding(0, dp(2f), 0, 0)
                    maxLines = 2
                    ellipsize = subtitleEllipsize
                },
            )
        }
        row.addView(texts)
        if (!trailing.isNullOrEmpty()) {
            row.addView(
                TextView(host).apply {
                    text = trailing
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, trailingSp)
                    setTextColor(onSurfaceVariant)
                    gravity = Gravity.END
                    setPadding(dp(8f), 0, 0, 0)
                },
            )
        }
        if (click != null) {
            row.setOnClickListener { click() }
        }
        if (longClick != null) {
            row.setOnLongClickListener {
                longClick()
                true
            }
        }
        if (click != null || longClick != null) {
            // 只有长按的行原本既不进焦点、也没有按下反馈（OCR r1）：
            // DPAD/读屏够不到，长按时也看不出有没有生效。
            row.isFocusable = true
            row.pressFeedback()
            if (click == null) {
                // pressFeedback 会把行置成可点；长按行没有点击动作，保持不可点，
                // 免得读屏念成「可点按」而点下去没反应（长按本身由 LONG_CLICKABLE 承担）。
                row.isClickable = false
            }
        }
        return row
    }

    protected fun divider(): View =
        View(host).apply {
            setBackgroundColor(outline)
            layoutParams =
                LinearLayout.LayoutParams(MATCH, dp(0.7f)).apply {
                    leftMargin = dp(16f)
                    rightMargin = dp(16f)
                }
        }

    protected fun monoLabel(
        text: String,
        size: Float,
        tint: Int,
    ): TextView = label(text, size, tint).apply { typeface = Typeface.MONOSPACE }

    protected fun sheet(): CodaSheet = CodaSheet(host)

    // ------------------------------------------------------------ 分组卡片

    /**
     * 分组卡片的圆角，与设置页的 settings_card_corner 一致。
     *
     * 尺寸资源在页面存活期内不变，之前每张卡片/每一行都 getDimension 一次（#563）。
     */
    private val groupCorner: Float by lazy { host.resources.getDimension(R.dimen.settings_card_corner) }

    /** 与设置页同形的卡片：底色、圆角、零描边零阴影由 MaterialCardView 承担。 */
    protected fun groupCard(): MaterialCardView =
        MaterialCardView(host).apply {
            layoutParams =
                LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    marginStart = dp(16f)
                    marginEnd = dp(16f)
                }
            setCardBackgroundColor(surfaceContainerLow)
            cardElevation = 0f
            strokeWidth = 0
            // 外壳只是布局容器，点击由内部的行/内容处理。
            // 给没有 OnClickListener 的容器开 clickable/focusable 会多出空的焦点与
            // 无障碍节点，读屏念成「可点击」却按不动，DPAD 也要多按一倍次数（#576）。
            isClickable = false
            isFocusable = false
        }

    /**
     * 分组标题，对齐设置页：48dp 高、水平 16dp（卡片本身已让出 16dp）、主题色加粗。
     */
    protected fun groupHeader(text: String): TextView =
        TextView(host).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(primary)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(48f))
            setPadding(dp(16f), 0, dp(16f), 0)
        }

    /**
     * 把一个分组的行拼成设置页那样的一张卡片。
     *
     * 组首只保留上圆角、组末只保留下圆角，中间是直角；相邻行之间插一条与页面背景同色的
     * 细缝，让卡片在行与行之间断开。行本身由调用方构造，内部不要再设左右外边距。
     */
    protected fun cardGroup(rows: List<View>): List<View> {
        if (rows.isEmpty()) return emptyList()
        val out = ArrayList<View>(rows.size * 2)
        rows.forEachIndexed { index, row ->
            val isFirst = index == 0
            val isLast = index == rows.lastIndex
            val card = groupCard()
            if (row is MaterialCardView) {
                // 整张卡片本身就是一行（例如信息卡）：取走内容挂到本分组的外壳上。
                // 直接把 MaterialCardView 塞进 groupCard 会形成双层卡片——
                // 内层保留自己的圆角/背景/内边距，与外层分组形状叠加（#575）。
                val inner = ArrayList<View>(row.childCount)
                for (i in 0 until row.childCount) inner.add(row.getChildAt(i))
                // 卡片自身的交互与边距要搬到外壳（OCR #821）：外壳明确不可点，
                // 只搬子视图会把整卡的 click/long-click/内边距全丢掉。
                val click = extractClickListener(row)
                val longClick = extractLongClickListener(row)
                val wasClickable = row.isClickable
                val padL = row.contentPaddingLeft
                val padT = row.contentPaddingTop
                val padR = row.contentPaddingRight
                val padB = row.contentPaddingBottom
                // marginStart/End 在未布局的新卡上还没解析进 left/right（OCR r10）：
                // 只拷绝对边距会读到 0，相对边距必须一并搬。
                val margins = (row.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                    intArrayOf(it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin, it.marginStart, it.marginEnd)
                }
                row.removeAllViews()
                // 子视图自带的 LayoutParams（宽高、边距、对齐、权重）要跟着搬；
                // 一律换成 MATCH/WRAP 会让源卡片里带权重或边距的内容铺错（OCR r1）。
                inner.forEach { child ->
                    card.addView(child, child.layoutParams ?: ViewGroup.LayoutParams(MATCH, WRAP))
                }
                // 源卡片自身的视觉与状态也要搬（OCR r1）：底色/描边/阴影/透明度/可用性/
                // 可见性/无障碍描述，否则调用方给的警示底色之类的状态会丢。
                card.setCardBackgroundColor(row.cardBackgroundColor)
                card.strokeWidth = row.strokeWidth
                card.strokeColor = row.strokeColor
                card.cardElevation = row.cardElevation
                card.alpha = row.alpha
                card.isEnabled = row.isEnabled
                card.visibility = row.visibility
                if (row.contentDescription != null) {
                    card.contentDescription = row.contentDescription
                }
                card.setContentPadding(padL, padT, padR, padB)
                if (margins != null) {
                    (card.layoutParams as? ViewGroup.MarginLayoutParams)?.let { outer ->
                        // 源卡片的零边距不该把 groupCard 默认的 16dp 左右留白冲掉（OCR r1），
                        // 所以只有源值非零才覆盖对应轴；没设过的相对边距会落到 left/right 上、
                        // 同样读出 0，这里一并跳过。
                        if (margins[0] != 0) outer.leftMargin = margins[0]
                        if (margins[1] != 0) outer.topMargin = margins[1]
                        if (margins[2] != 0) outer.rightMargin = margins[2]
                        if (margins[3] != 0) outer.bottomMargin = margins[3]
                        if (margins[4] != 0) outer.marginStart = margins[4]
                        if (margins[5] != 0) outer.marginEnd = margins[5]
                        card.layoutParams = outer
                    }
                }
                if (wasClickable || click != null) {
                    if (click != null) {
                        card.isClickable = true
                        card.isFocusable = true
                        card.setOnClickListener(click)
                    } else if (row.hasOnClickListeners()) {
                        // 反射被 hidden-API 拦下时不能静默丢交互（OCR r10）：
                        // 原卡片确实挂着监听器，外壳把事件转发回原卡片，由它自己的监听器处理。
                        card.isClickable = true
                        card.isFocusable = true
                        card.setOnClickListener { row.performClick() }
                        AppLog.w("WorkspacePage", "读不到卡片的点击监听器，外壳改为转发事件给原卡片")
                    } else {
                        // 原卡片只是被置成了可点、实际没有监听器：再装个空转发，外壳就成了
                        // 读屏念得出、DPAD 聚得着、点了却没反应的控件（OCR r1），不如不开放点击。
                        AppLog.w("WorkspacePage", "卡片可点但没有点击监听器，外壳不再接受点击")
                    }
                }
                if (longClick != null) {
                    card.isLongClickable = true
                    card.setOnLongClickListener(longClick)
                } else if (row.isLongClickable) {
                    card.isLongClickable = true
                    card.setOnLongClickListener { row.performLongClick() }
                }
            } else {
                card.addView(row, ViewGroup.LayoutParams(MATCH, WRAP))
            }
            applyGroupShape(card, isFirst, isLast)
            if (!isFirst) out.add(cardGap())
            out.add(card)
        }
        return out
    }

    /** 取视图已注册的点击监听器（OCR #821）：View 无公开 getter，反射 ListenerInfo。 */
    private fun extractClickListener(v: View): View.OnClickListener? =
        runCatching {
            val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(v)
                ?: return null
            info.javaClass.getDeclaredField("mOnClickListener").apply { isAccessible = true }.get(info) as? View.OnClickListener
        }.getOrNull()

    private fun extractLongClickListener(v: View): View.OnLongClickListener? =
        runCatching {
            val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(v)
                ?: return null
            info.javaClass.getDeclaredField("mOnLongClickListener").apply { isAccessible = true }.get(info) as? View.OnLongClickListener
        }.getOrNull()

    /** 组内断缝：与页面背景同色的一条细线。 */
    protected fun cardGap(): View =
        View(host).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(3f))
            setBackgroundColor(surface)
        }

    /**
     * 信息卡：标题 + 若干行说明，整张作为一行。用于"当前工作区""仓库状态"这类展示块。
     * 与设置页卡片同形，单独一张时四角都是圆角。
     */
    protected fun infoCard(
        iconRes: Int?,
        titleText: String,
        lines: List<String>,
        click: (() -> Unit)? = null,
    ): View {
        val body =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
                minimumHeight = dp(72f)
            }
        val head =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        if (iconRes != null) {
            head.addView(
                ImageView(host).apply {
                    setImageResource(iconRes)
                    setColorFilter(onSurfaceVariant)
                    val size = dp(20f)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(14f) }
                },
            )
        }
        head.addView(
            TextView(host).apply {
                text = titleText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            },
        )
        body.addView(head)
        for (line in lines) {
            body.addView(
                TextView(host).apply {
                    text = line
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(onSurfaceVariant)
                    setPadding(0, dp(3f), 0, 0)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                },
            )
        }
        if (click != null) {
            body.setOnClickListener { click() }
            body.pressFeedback(pressedScale = 0.98f)
        }
        val card = groupCard()
        card.addView(body, ViewGroup.LayoutParams(MATCH, WRAP))
        card.radius = groupCorner
        return card
    }

    /** 组首只给上圆角、组末只给下圆角，组内其余行是直角。 */
    private fun applyGroupShape(
        card: MaterialCardView,
        isFirst: Boolean,
        isLast: Boolean,
    ) {
        val corner = groupCorner
        card.shapeAppearanceModel =
            ShapeAppearanceModel
                .builder()
                .setTopLeftCornerSize(if (isFirst) corner else 0f)
                .setTopRightCornerSize(if (isFirst) corner else 0f)
                .setBottomLeftCornerSize(if (isLast) corner else 0f)
                .setBottomRightCornerSize(if (isLast) corner else 0f)
                .build()
    }

    /**
     * 卡片里的一行：可选图标、标题、副标题、尾部文字。内边距按设置页口径。
     *
     * 参数顺序必须与 [listRow] 一致：`click` 放到最后。Kotlin 的尾随 lambda 只会
     * 绑定到最后一个函数参数，之前 `longClick` 在后，调用点写成
     * `cardRow(...) { ... }` 时 lambda 静默变成了长按监听，点按完全没反应
     * （文件页的「上一级 / 新建文件 / 新建文件夹」即因此失效，#1002）。
     */
    protected fun cardRow(
        iconRes: Int?,
        titleText: String,
        subtitleText: String? = null,
        trailing: String? = null,
        minHeightDp: Int = 48,
        longClick: (() -> Unit)? = null,
        click: (() -> Unit)? = null,
    ): LinearLayout =
        buildRow(
            iconRes = iconRes,
            titleText = titleText,
            subtitleText = subtitleText,
            trailing = trailing,
            minHeightDp = minHeightDp,
            verticalPadDp = 12f,
            titleSp = 16f,
            subtitleSp = 14f,
            trailingSp = 13f,
            subtitleEllipsize = android.text.TextUtils.TruncateAt.MIDDLE,
            click = click,
            longClick = longClick,
        )

    /** 分组下方留白，避免两个分组贴在一起。 */
    protected fun groupSpacing(): View =
        View(host).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(20f))
        }

    // ------------------------------------------------------------ 操作区

    /** 操作区里的一项：图标、文字与点击动作。 */
    protected class Action(
        val iconRes: Int,
        val label: String,
        val click: () -> Unit,
    )

    /**
     * 操作区：与列表条目分开的一排并列按钮（#1005）。
     *
     * 文件页的「新建文件 / 新建文件夹」原本和目录条目一样是卡片行，紧贴在路径卡
     * 下面，看上去就是列表里的两个特殊条目。改成独立的一排描边按钮后，操作与
     * 浏览分成两块，也不会再和「目录 / 文件」两段卡片连成一片。
     *
     * 宽度不够时（双栏在手机上每栏只有半屏）自动改成一列：横排会把「新建文件夹」
     * 压成省略号，按钮看不出是什么。
     */
    protected fun actionArea(actions: List<Action>): View =
        ActionArea().apply {
            layoutParams =
                LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    marginStart = dp(16f)
                    marginEnd = dp(16f)
                    topMargin = dp(12f)
                    bottomMargin = dp(4f)
                }
            actions.forEach { addView(actionButton(it)) }
        }

    /** 横排放不下就竖排的操作区容器；布局方向在测量时按实际宽度定。 */
    private inner class ActionArea : LinearLayout(host) {
        private val gap = dp(8f)
        private val stackBelow = dp(300f)

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val available = MeasureSpec.getSize(widthMeasureSpec)
            val target =
                if (actionAreaStacks(available, stackBelow)) {
                    LinearLayout.VERTICAL
                } else {
                    LinearLayout.HORIZONTAL
                }
            if (target != orientation) {
                orientation = target
                for (i in 0 until childCount) {
                    // 只改 LayoutParams 的字段、不重新赋值：setLayoutParams 会
                    // requestLayout，在测量途中再请求布局会多跑一轮。
                    val lp = getChildAt(i).layoutParams as LinearLayout.LayoutParams
                    if (target == LinearLayout.VERTICAL) {
                        lp.width = MATCH
                        lp.height = WRAP
                        lp.weight = 0f
                        lp.topMargin = if (i == 0) 0 else gap
                    } else {
                        lp.width = 0
                        lp.height = WRAP
                        lp.weight = 1f
                        lp.topMargin = 0
                    }
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun actionButton(action: Action): View =
        LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            // 横排时等分整行宽度：两个动作各占一半，不会一长一短。
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            minimumHeight = dp(44f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background =
                android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(22f).toFloat()
                    setColor(surfaceContainerLow)
                    setStroke(dp(1f), outline)
                }
            isClickable = true
            isFocusable = true
            // 读屏名称由里面的文字给出：再设 contentDescription 会把同一句话念两遍。
            addView(
                ImageView(host).apply {
                    setImageResource(action.iconRes)
                    setColorFilter(onSurfaceVariant)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    val size = dp(18f)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(6f) }
                },
            )
            addView(
                TextView(host).apply {
                    text = action.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            setOnClickListener { action.click() }
            pressFeedback(pressedAlpha = 0.6f)
        }
}
