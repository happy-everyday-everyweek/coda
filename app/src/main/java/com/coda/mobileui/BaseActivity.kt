package com.coda.mobileui

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.coda.mobileui.ui.CodaTheme
import com.coda.mobileui.ui.SheetScrimHost
import com.coda.mobileui.ui.codaSheetScrim
import com.google.android.material.color.DynamicColors
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

/**
 * 全部页面的公共基类，负责把用户设置真正作用到界面上：
 * 界面字号、自定义主色、自动取色、深浅主题。
 */
open class BaseActivity :
    androidx.appcompat.app.AppCompatActivity(),
    SheetScrimHost {
    /**
     * 当前页面的 backdrop 图层（#1136）。
     *
     * Compose 根节点把整页内容录进这个 LayerBackdrop，CodaSheet 遮罩与顶栏/底部栏的
     * 玻璃/模糊（backdrop 库）都从它采样；在 setCodaContent 第一次组合时赋值。
     */
    internal var codaBackdrop: LayerBackdrop? by mutableStateOf(null)
        private set

    @Composable
    override fun sheetScrimModifier(): Modifier = codaSheetScrim(codaBackdrop)

    /**
     * 以 Compose 承载页面内容（#1136）。
     *
     * 保留 BaseActivity 的字体缩放、主题/动态取色、种子色色板初始化，只把 View 层换成
     * Compose：根节点套 CodaTheme 与 Surface（背景色来自 ColorScheme），并用
     * `layerBackdrop` 把内容录进 [codaBackdrop] 供模糊/玻璃采样。
     */
    protected fun setCodaContent(content: @Composable (LayerBackdrop) -> Unit) {
        setContent {
            CodaTheme {
                val backdrop = rememberLayerBackdrop()
                SideEffect { codaBackdrop = backdrop }
                Surface(
                    modifier = Modifier.fillMaxSize().layerBackdrop(backdrop),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    content(backdrop)
                }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        val store = SettingsStore.get(newBase)
        val config = Configuration(newBase.resources.configuration)
        // 应用档位是相对倍率，乘在系统字号之上：绝对赋值会把无障碍大字号
        // 还原成应用预设，依赖大字号阅读的用户进应用后字反而变小。
        config.fontScale =
            newBase.resources.configuration.fontScale *
            SettingsStore.FONT_SCALES[
                store.fontScaleIndex.coerceIn(SettingsStore.FONT_SCALES.indices),
            ]
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val store = SettingsStore.get(this)
        // OCR low #638：夜间模式已由 CodaApp.onCreate 统一设置（用户切换时由设置页
        // 显式调用）。此处重复设置会在 Activity 创建期触发不必要的重建/闪屏，删掉。
        // 自动取色只在系统真的支持动态取色时生效；Android 8–11 与没有 Material You
        // 取色的设备保持静态色板，此时必须回落到用户已选的主色，否则选了也不生效。
        val dynamicColor =
            store.autoColor &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                DynamicColors.isDynamicColorAvailable()
        if (!dynamicColor) {
            setTheme(SettingsStore.ACCENT_THEMES[store.accentIndex.coerceIn(SettingsStore.ACCENT_THEMES.indices)])
        }
        // 任意种子色（路线 A）：自定义种子色生效时，有色角色由 PaletteColors 从生成的
        // 色板里取，不再吸附到 8 档预设。色板在后台线程算（见 PaletteState），主线程只做
        // 一次 volatile 读：没算好就先用回落色板渲染，算完再重建一次页面。
        val seed =
            if (dynamicColor) {
                null
            } else {
                SettingsStore.accentArgb(store.customAccentHex)
            }
        if (seed != null) {
            val key = PaletteState.Key(seed, store.paletteStyle, isDarkConfiguration())
            val ready = PaletteState.paletteFor(key)
            if (ready != null) {
                PaletteState.activate(key, ready)
            } else {
                PaletteState.request(key) { palette ->
                    PaletteState.activate(key, palette)
                    runOnUiThread {
                        // 页面可能已经销毁（用户返回了），只在还活着时重建；
                        // 重建后 onCreate 会命中已算好的色板，不会再次 request。
                        if (!isFinishing && !isDestroyed) recreate()
                    }
                }
            }
        } else {
            // 预设色板 / 系统动态取色：清掉上一份种子色色板，取色回落主题属性。
            PaletteState.clearActive()
        }
        super.onCreate(savedInstanceState)
        if (dynamicColor) {
            DynamicColors.applyToActivityIfAvailable(this)
            // OCR low #54：动态取色只替换主题属性，xml 里的 windowBackground 仍是
            // 静态色板，转场/启动会露出不同源的底色。运行时把窗口底色同步成
            // 解析后的 colorSurface，兼顾不透明（不闪黑边）与同源。
            runCatching {
                val surface =
                    com.google.android.material.color.MaterialColors.getColor(
                        window.decorView,
                        com.google.android.material.R.attr.colorSurface,
                    )
                if (surface != 0) {
                    window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(surface))
                } else {
                    // colorSurface 解析失败（如子类套了非 Material 主题）时返回 0，
                    // ColorDrawable(0) 全透明，等于把窗口底色设没了；此时保持原背景。
                    android.util.Log.w("BaseActivity", "colorSurface 未能解析，跳过窗口底色同步")
                }
                // 静默吞掉异常会让真正的错误（窗口未附着等）毫无线索，这里记录日志。
            }.onFailure { android.util.Log.w("BaseActivity", "同步窗口底色失败", it) }
        }
        // 图标颜色跟随主色，每次进入页面同步一次，保证与设置一致。
        AppIconManager.apply(this, store.iconSlot)
    }

    /** 当前配置是否深色（色板按明暗两套生成，必须用同一口径判定）。 */
    private fun isDarkConfiguration(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
