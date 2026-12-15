package com.coda.mobileui

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import com.coda.mobileui.core.PetMood
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy

/**
 * 设置页顶部的"宠物站台"。
 *
 * 它趴在第一张卡片上边缘：先把头发那块画成卡片顶部的圆角，再让宠物压在边缘上。
 * 关掉宠物时，这块整体让位，不占高度也不留空白。
 */
class PetStageView(
    context: Context,
) : LinearLayout(context) {
    private val pet = PetView(context)

    /**
     * 皮肤请求令牌：每次 bind 自增，只有最新一次的结果会被应用（OCR #922 high）。
     * 后台解析可能乱序完成，没有令牌时快速切页/切形象会显示过期皮肤。
     */
    private var skinToken = 0
    private val hint = android.widget.TextView(context)

    init {
        orientation = VERTICAL
        gravity = android.view.Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(6), 0, 0)

        pet.layoutParams = LayoutParams(dp(78), LayoutParams.WRAP_CONTENT)
        addView(pet)

        hint.apply {
            textSize = 11.5f
            setTextColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this@PetStageView,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    Color.GRAY,
                ),
            )
            setPadding(0, dp(2), 0, dp(10))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        addView(hint)
    }

    /**
     * 按当前设置装配。
     *
     * 形象取设置里选的那份；主题色直接用当前 Activity 的 colorPrimary，
     * 所以换主色或开自动取色之后，这只小家伙会跟着变。
     */
    fun bind(
        ctx: Context,
        pageKey: String = "pet",
    ) {
        val store = SettingsStore.get(ctx)
        // 先按页面判断该不该出现：总开关与该页场景开关都得成立
        if (!store.petSettingsVisible(pageKey)) {
            // GONE 本身已让本视图不占高度，再改 layoutParams 会在下次可见时留下高度 0 的残留
            visibility = View.GONE
            // 作废在途请求：视图已经隐藏，上一次「可见」时发起的回调不能再把皮肤写进来，
            // 否则再次可见若没重新 bind，会停留在旧的 skinId 上（OCR #922 medium）。
            ++skinToken
            return
        }
        visibility = View.VISIBLE
        // 皮肤解析要读皮肤目录，放后台做（#922）：先按当前皮肤渲染，
        // 结果回到主线程再换，设置页打开时不再卡一下。
        val token = ++skinToken
        PetSkins.resolveCooperatively(ctx.applicationContext, store.petSkinId, isCancelled = { token != skinToken }) { skin ->
            // 迟到的旧请求直接丢弃，避免覆盖更新的一次 bind。
            // 不按 isAttachedToWindow 过滤（OCR #922 medium）：bind 常在视图挂载前调用
            // （设置页在 apply{} 里构建），过滤掉会让解析结果永远落不到视图上；
            // 往视图写皮肤是幂等的，挂载后照常显示。占位皮肤也不覆盖已渲染的真实形象
            // （空调色板会把宠物清空，OCR #922 high），判定规则统一在 PetSkinsThreadPolicy。
            if (token == skinToken && PetSkinsThreadPolicy.shouldApply(pet.skin, skin)) {
                pet.skin = skin
            }
        }
        pet.reduceMotion = store.petReduceMotionEffective(ctx)

        hint.text = hintFor()
        // 设置页里它只是趴在旁边看着，不占用运行状态
        pet.setMood(PetMood.IDLE, animate = false)
        pet.setOnClickListener {
            // 原项目的"来回蹭"交互：播 manifest 里 interactions.pet 那一段
            pet.pet()
        }
        // 可点却没有无障碍标签时，TalkBack 只会念「按钮」，用户无从知道点了会发生什么
        // （OCR #888）。用与可见提示一致的文案，屏幕阅读器与视觉提示不再分叉。
        pet.contentDescription = hintFor()
    }

    private fun hintFor(): String = "点一下，它会动一动"

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pet.animating = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        pet.animating = true
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
