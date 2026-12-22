package com.coda.mobileui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.shape.ShapeAppearanceModel

/** 设置行的交互回调。key 形如 theme=1、accent=2、code_line_numbers。 */
interface SettingsActionListener {
    fun onRadioSelect(key: String)

    fun onToggleChange(
        key: String,
        checked: Boolean,
    )

    fun onValueClick(key: String)
}

/**
 * 设置行的最小高度（MD3 ListItem 规范，issue #1103）。
 *
 * 无副标题 56dp、带副标题 72dp；系统字号放大时按 fontScale 同步放大，
 * 下限 48dp（最小触控目标，见 dimens.xml 的 touch_min）。
 * 这里是"最小高"，标题自身换行或长副标题仍会把行撑得更高，不会被裁切。
 * 抽成纯函数，便于在 JVM 单元测试里钉住这三个数字。
 */
internal object SettingsRowHeight {
    // 规范数字用于纯 JVM 用例和 dimens 一致性校验；运行时统一读
    // values/dimens.xml 的 settings_row_min_height_*，避免 XML 与代码手工同步。
    const val SINGLE_LINE_DP = 56f
    const val TWO_LINE_DP = 72f
    const val FLOOR_DP = 48f

    /** 基础像素高按 fontScale 放大，并以最小触控目标为下限。 */
    fun scaledMinHeightPx(
        basePx: Int,
        fontScale: Float,
        floorPx: Int,
    ): Int = maxOf(floorPx, (basePx * fontScale + 0.5f).toInt())
}

/**
 * 设置行渲染。
 *
 * 形状对齐 Lawnchair 16 的 MD3 分组实现（PreferenceGroupItem）：
 * 同一个分组共用一张卡片的轮廓——组内首行只保留上方大圆角、组内末行只保留下方大圆角，
 * 中间各行都是直角；相邻行之间插一条与页面背景同色的细线，使卡片在行与行之间断开。
 */
object SettingsViewBuilder {
    fun render(
        context: Context,
        container: LinearLayout,
        rows: List<SettingRow>,
        listener: SettingsActionListener? = null,
        /**
         * 卡片自身的左右外边距（像素）。
         *
         * 未传（-1）时取 settings_card_margin（16dp），用于没有外层留白的
         * 页面容器（SettingsActivity / SettingsDetailActivity）。宿主在
         * CodaSheet 里传 0：sheet 内容区已有 content_padding_h（16dp）留白，
         * 卡片贴齐后，卡片内文字 = 内容区 16dp + 卡片内距 settings_card_text_inset
         * (16dp) = 32dp；CodaSheet 会把标题/副标题同步缩进到同一竖线。
         *
         * 【位置必须在 onCategoryClick 之前】Kotlin 的尾随 lambda 只绑定最后一个
         * 参数。这个参数放在末尾时，`render(a, b, c) { ... }` 里的花括号会被当成
         * 往 Int 位置传 lambda，三个调用点会一起编译失败。
         */
        horizontalInsetPx: Int = -1,
        onCategoryClick: ((String) -> Unit)? = null,
    ) {
        val inflater = LayoutInflater.from(context)
        val corner = context.resources.getDimension(R.dimen.settings_card_corner)
        // 卡片自身的左右外距。传 0 时清零，其余情况沿用布局里的 settings_card_margin。
        val cardMargin = context.resources.getDimensionPixelSize(R.dimen.settings_card_margin)
        // 单选项按分组记录：互斥只发生在同一视觉分组内（Header/Custom 是边界），
        // 全页扁平集合会把别的分组的选中一并清掉。
        val radioRows = mutableListOf<Triple<View, MaterialRadioButton, Int>>()
        var radioGroup = 0
        // 卡片内文字离卡片边缘的距离。这是卡片内部排版，与宿主留白无关，
        // 所以固定取值，不跟着 horizontalInsetPx 走（否则传 0 时文字贴边）。
        val cardTextInset = context.resources.getDimensionPixelSize(R.dimen.settings_card_text_inset)
        // 卡片自身的左右外距：未显式指定时取 settings_card_margin（16dp），
        // 宿主在 CodaSheet 里调用时传 0，卡片贴齐 sheet 的 content_padding_h 留白。
        val cardInset =
            if (horizontalInsetPx >= 0) {
                horizontalInsetPx
            } else {
                cardMargin
            }
        // 分组标题的水平内边距对齐**行文字**而不是卡片边缘：
        // = 卡片外距 + 卡片内距；带图标的 Category 组再加上图标和间隔（见下方
        // 分组首行判断）。默认无图标 16 + 16 = 32dp；CodaSheet 里 0 + 16 = 16dp，
        // 加上 sheet 内容区自身的 content_padding_h(16dp) 后同样是 32dp，
        // 与 sheet 标题（CodaSheet.alignSheetTitleWithSettingsList）同一竖线。
        val categoryIconInset =
            context.resources.getDimensionPixelSize(R.dimen.settings_category_icon) +
                context.resources.getDimensionPixelSize(R.dimen.settings_category_icon_gap)
        // 记录卡片文字相对容器左缘的缩进（cardInset + cardTextInset），供 CodaSheet
        // 把标题/副标题对齐到同一条竖线；重复 render 复用同一容器时覆盖为最新值，
        // 不会残留旧值。CodaSheet 内嵌设置列表请传 horizontalInsetPx = 0，
        // 否则缩进量会包含 cardInset，标题会按实际卡片文字位置对齐。
        container.setTag(R.id.coda_settings_list, cardInset + cardTextInset)

        // 未知 kind 的 Custom 行 buildRow 只会返回 null，但在这之前它已经推进了
        // radioGroup、并把相邻行当成分组边界——不可见的行会悄悄切断单选互斥与卡片分组，
        // 还会多插一条断开缝。先在入口过滤掉，后续分组/边界计算只看到真正会渲染的行。
        val visibleRows =
            rows.filterNot { row ->
                if (row is SettingRow.Custom && !row.isRenderable()) {
                    android.util.Log.w("SettingsView", "unknown custom row kind: ${row.kind}")
                    true
                } else {
                    false
                }
            }

        visibleRows.forEachIndexed { index, row ->
            if (row is SettingRow.Header) {
                radioGroup++
                val header = inflater.inflate(R.layout.view_settings_header, container, false)
                header.findViewById<TextView>(R.id.header_title).text = row.title
                // 分组首行决定标题缩进：Category 行带 24dp 图标 + 16dp 间隔，
                // 标题按卡片外距 + 卡片内距 + 图标位对齐到分类文字左缘；
                // 其余行（Value/Toggle/Radio，以及可见的 Custom 行：热力图、宠物舞台）
                // 没有图标，按卡片外距 + 卡片内距。
                // visibleRows 已过滤掉不可渲染的 Custom 行，直接取分组首行即可。
                val firstContent =
                    visibleRows
                        .drop(index + 1)
                        .takeWhile { it !is SettingRow.Header }
                        .firstOrNull()
                val headerInset =
                    cardInset + cardTextInset + (if (firstContent is SettingRow.Category) categoryIconInset else 0)
                header.setPadding(headerInset, header.paddingTop, headerInset, header.paddingBottom)
                container.addView(header)
                return@forEachIndexed
            }

            // 自定义视图自带容器样式，不参与分组圆角，前后也不需要组内分隔线。
            // 热力图例外：它已经是标准卡片容器，按普通行参与分组与分隔。
            val isCustom = row is SettingRow.Custom && row.kind != SettingRow.Custom.KIND_HEATMAP
            // Custom 行同样是分组边界：它自带卡片，紧贴的普通行必须另起圆角，
            // 否则直角边与 Custom 卡片视觉粘连。
            val prevIsBoundary =
                index == 0 || visibleRows[index - 1] is SettingRow.Header ||
                    (visibleRows[index - 1] as? SettingRow.Custom)?.let { it.kind != SettingRow.Custom.KIND_HEATMAP } == true
            val nextIsBoundary =
                index == visibleRows.lastIndex || visibleRows[index + 1] is SettingRow.Header ||
                    (visibleRows[index + 1] as? SettingRow.Custom)?.let { it.kind != SettingRow.Custom.KIND_HEATMAP } == true
            val isFirstInGroup = prevIsBoundary
            val isLastInGroup = nextIsBoundary
            if (isCustom) radioGroup++
            val prevIsCustom =
                index > 0 &&
                    (visibleRows[index - 1] as? SettingRow.Custom)?.let { it.kind != SettingRow.Custom.KIND_HEATMAP } == true
            if (!isFirstInGroup && !isCustom && !prevIsCustom) {
                val gap = inflater.inflate(R.layout.view_settings_gap, container, false)
                // 断开缝要跟卡片同宽：卡片此时可能有 0 或 16dp 的左右外距，
                // 让缝也带上同样的外距，否则缝会比卡片宽出一截，
                // 分组之间看起来就是「一条线横穿整屏」。
                (gap.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.marginStart = cardInset
                    lp.marginEnd = cardInset
                    gap.layoutParams = lp
                }
                container.addView(gap)
            }
            val view =
                buildRow(inflater, container, row, radioRows, listener, onCategoryClick, cardTextInset, radioGroup)
                    ?: return@forEachIndexed
            if (!isCustom) applyGroupShape(view, corner, isFirstInGroup, isLastInGroup)
            // 两层缩进各管一层：卡片外距（cardInset）随宿主归零，
            // 卡片内文字内距恒为 cardTextInset。分组标题按卡片外距 + 卡片内距
            // （Category 组再加图标位）计算，因此无论默认路径还是 CodaSheet 路径，
            // 标题左缘都与行文字一致。
            view.findViewById<View?>(R.id.row_inner)?.let { inner ->
                inner.setPadding(cardTextInset, inner.paddingTop, cardTextInset, inner.paddingBottom)
            }
            // 卡片外距：显式传入的 inset（含 0 与任意非负值）都生效，
            // 与分组标题的 cardInset 对齐；未显式传入时保持布局默认。
            if (horizontalInsetPx >= 0) {
                (view.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.marginStart = horizontalInsetPx
                    lp.marginEnd = horizontalInsetPx
                    view.layoutParams = lp
                }
            }
            container.addView(view)
        }

        // 单选项：点击立即更新本组选中态（不等宿主重渲染），互斥只在同组内。
        // 空 key 不回调：那是「无动作」的行，回调空串会让宿主误处理。
        radioRows.forEach { (rowView, radio, group) ->
            rowView.setOnClickListener {
                val key = rowView.getTag(R.id.tag_setting_key) as? String
                // 空 key / 无回调是「无动作」行：必须在改动同组选中态之前退出，
                // 否则点一下会把真实选中项在视觉上清掉，而设置值仍停留在原项。
                if (key.isNullOrEmpty() || listener == null) return@setOnClickListener
                radioRows.forEach { (_, other, otherGroup) ->
                    if (otherGroup == group) other.isChecked = other === radio
                }
                listener.onRadioSelect(key)
            }
        }
    }

    private fun buildRow(
        inflater: LayoutInflater,
        container: LinearLayout,
        row: SettingRow,
        radioRows: MutableList<Triple<View, MaterialRadioButton, Int>>,
        listener: SettingsActionListener?,
        onCategoryClick: ((String) -> Unit)?,
        // 卡片内文字内距由 render 算好后传进来；卡片外距由 render 统一设置，
        // buildRow 不再接收 horizontalInsetPx。
        // 不能在这里直接引用 render 的局部量——buildRow 是独立函数，
        // 看不到那边的局部量（CI 报过 Unresolved reference）。
        // cardTextInset：卡片内文字内距，独立于卡片外距，见 render 里的说明。
        cardTextInset: Int = 0,
        // 当前单选分组号，由 render 维护。
        radioGroup: Int = 0,
    ): View? =
        // Header 在 render 里提前处理，不会进到这里；不再保留不可达的 null 分支。
        when (row) {
            is SettingRow.Header -> {
                error("Header 由 render 直接处理，不应进入 buildRow")
            }

            is SettingRow.Category -> {
                inflater
                    .inflate(R.layout.view_settings_category, container, false)
                    .apply {
                        findViewById<TextView>(R.id.category_title).text = row.title
                        findViewById<TextView>(R.id.category_summary).text = row.summary
                        findViewById<ImageView>(R.id.category_icon).setImageResource(row.iconRes)
                        setOnClickListener { onCategoryClick?.invoke(row.page) }
                        // 卡片内文字内距用固定值 cardTextInset，与 Value/Toggle 行完全同一套。
                        findViewById<View?>(R.id.category_inner)?.let { inner ->
                            inner.setPadding(cardTextInset, inner.paddingTop, cardTextInset, inner.paddingBottom)
                        }
                        // 分类入口也是「标题 + 摘要」两行，与 Value/Toggle 用同一套最小高。
                        applyRowMinHeight(findViewById(R.id.category_inner), hasSecondaryText = row.summary.isNotEmpty())
                        // 卡片外距由 render 统一按 horizontalInsetPx 设置，这里不再重复。
                    }
            }

            is SettingRow.Value -> {
                inflater
                    .inflate(R.layout.view_settings_row, container, false)
                    .apply {
                        findViewById<TextView>(R.id.row_title).text = row.title
                        findViewById<TextView>(R.id.row_subtitle).apply {
                            text = row.value
                            // 空描述就不占位：以前无条件 VISIBLE，传空串会留出一块
                            // 空白高度，行看起来像多了一段莫名间隙。
                            visibility = if (row.value.isEmpty()) View.GONE else View.VISIBLE
                        }
                        applyRowMinHeight(findViewById(R.id.row_inner), hasSecondaryText = row.value.isNotEmpty())
                        if (row.key.isNotEmpty() && listener != null) {
                            setOnClickListener { listener.onValueClick(row.key) }
                        } else {
                            isClickable = false
                            isFocusable = false
                        }
                    }
            }

            is SettingRow.Toggle -> {
                inflater
                    .inflate(R.layout.view_settings_row, container, false)
                    .apply {
                        findViewById<TextView>(R.id.row_title).text = row.title
                        findViewById<TextView>(R.id.row_subtitle).apply {
                            text = row.subtitle
                            // 空副标题不占位：与 Value 行同口径（OCR #1127）。
                            // 空 TextView 会带上 2dp marginTop 又多占一行，同组里凭空
                            // 多出一段间隙，56dp 单行最小高也就失去意义。
                            visibility = if (row.subtitle.isEmpty()) View.GONE else View.VISIBLE
                        }
                        applyRowMinHeight(findViewById(R.id.row_inner), hasSecondaryText = row.subtitle.isNotEmpty())
                        val switch = findViewById<MaterialSwitch>(R.id.row_switch)
                        switch.visibility = View.VISIBLE
                        switch.isChecked = row.checked
                        switch.isClickable = false
                        if (listener != null && row.key.isNotEmpty()) {
                            // 上报值以控件当前状态为准：闭包捕获渲染时的 row.checked
                            // 在连续点击/宿主不重建时会反复上报同一个目标值。
                            setOnClickListener {
                                switch.toggle()
                                listener.onToggleChange(row.key, switch.isChecked)
                            }
                        } else {
                            // 空 key / 无回调的行不可交互，否则开关会翻到与落盘值不符的状态。
                            isClickable = false
                            isFocusable = false
                        }
                    }
            }

            is SettingRow.Radio -> {
                inflater
                    .inflate(R.layout.view_settings_row_radio, container, false)
                    .apply {
                        findViewById<TextView>(R.id.row_title).text = row.title
                        val radio = findViewById<MaterialRadioButton>(R.id.row_radio)
                        radio.isChecked = row.checked
                        // 按钮本身不可点：点按钮与点行必须走同一条回调，
                        // 否则按钮本地勾选了但设置值从未生效。
                        radio.isClickable = false
                        radio.isFocusable = false
                        setTag(R.id.tag_setting_key, row.key)
                        radioRows += Triple(this, radio, radioGroup)
                        applyRowMinHeight(findViewById(R.id.row_inner), hasSecondaryText = false)
                    }
            }

            // 自定义视图行：按 kind 造控件，由页面决定具体长什么样。
            is SettingRow.Custom -> {
                if (row.kind == SettingRow.Custom.KIND_HEATMAP) {
                    // 直接复用标准设置行卡片：外距、圆角、底色、宽度与高度自适应
                    // 都已经由 view_settings_row 定义好，这里只把内容区换成热力图。
                    inflater.inflate(R.layout.view_settings_row, container, false).apply {
                        val inner = findViewById<LinearLayout>(R.id.row_inner)
                        inner.removeAllViews()
                        inner.orientation = LinearLayout.VERTICAL
                        inner.gravity = android.view.Gravity.NO_GRAVITY
                        val heat = UsageHeatmapView(container.context)
                        // 点格子把这一天的用量写到下面那行字里。
                        val detail =
                            TextView(container.context).apply {
                                text = "点方格查看当天用量"
                                setTextColor(
                                    PaletteColors.getColor(
                                        this,
                                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                                        android.graphics.Color.GRAY,
                                    ),
                                )
                                textSize = 11.5f
                                setPadding(0, (8f * resources.displayMetrics.density).toInt(), 0, 0)
                            }
                        heat.setOnClickListener {
                            val cell = heat.cellAt(it.x, it.y)
                            detail.text = heat.describe(cell) ?: "点方格查看当天用量"
                        }
                        // 热力图宽度随周数变化，放横向滚动里，避免窄屏被压缩。
                        inner.addView(
                            android.widget.HorizontalScrollView(container.context).apply {
                                isHorizontalScrollBarEnabled = false
                                addView(heat)
                            },
                        )
                        inner.addView(detail)
                        heat.bind(row.data)
                    }
                } else if (row.kind == SettingRow.Custom.KIND_PET_STAGE) {
                    PetStageView(container.context).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                        // row.key 就是页面 key（pet / appearance / usage …），
                        // 由 SettingsData 决定把这一行放进哪一页，显示与否交给设置判定。
                        bind(container.context, row.key.ifEmpty { "pet" })
                    }
                } else {
                    // 未知 kind 不静默吞掉：返回 null 时这一行会直接消失，事后很难查。
                    android.util.Log.w("SettingsView", "unknown custom row kind: ${row.kind}")
                    null
                }
            }
        }

    /** 该 Custom 行是否会真正渲染出视图；未知 kind 在 buildRow 里返回 null。 */
    private fun SettingRow.Custom.isRenderable(): Boolean =
        kind == SettingRow.Custom.KIND_HEATMAP || kind == SettingRow.Custom.KIND_PET_STAGE

    /**
     * 按 MD3 ListItem 规范设置行内容区的最小高度：无副标题 56dp、带副标题 72dp，
     * 随系统 fontScale 放大，下限 touch_min（48dp）。基础值与 XML 共用
     * dimens.xml 的 settings_row_min_height_*，见 [SettingsRowHeight]。
     *
     * [inner] 由调用方按 id 从布局取出（非空），布局里 id 缺失会直接抛出而不是静默失效。
     */
    private fun applyRowMinHeight(
        inner: View,
        hasSecondaryText: Boolean,
    ) {
        val res = inner.resources
        val basePx =
            res.getDimensionPixelSize(
                if (hasSecondaryText) {
                    R.dimen.settings_row_min_height_two_line
                } else {
                    R.dimen.settings_row_min_height_single
                },
            )
        val floorPx = res.getDimensionPixelSize(R.dimen.touch_min)
        inner.minimumHeight = SettingsRowHeight.scaledMinHeightPx(basePx, res.configuration.fontScale, floorPx)
    }

    /** 组首只给上圆角、组末只给下圆角，组内其余行是直角。 */
    private fun applyGroupShape(
        view: View,
        corner: Float,
        isFirst: Boolean,
        isLast: Boolean,
    ) {
        val card = view as? MaterialCardView ?: return
        card.shapeAppearanceModel =
            ShapeAppearanceModel
                .builder()
                .setTopLeftCornerSize(if (isFirst) corner else 0f)
                .setTopRightCornerSize(if (isFirst) corner else 0f)
                .setBottomLeftCornerSize(if (isLast) corner else 0f)
                .setBottomRightCornerSize(if (isLast) corner else 0f)
                .build()
    }
}
