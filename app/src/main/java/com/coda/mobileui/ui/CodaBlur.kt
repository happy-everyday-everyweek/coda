package com.coda.mobileui.ui

import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.coda.mobileui.SettingsStore
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.highlight.Highlight
import java.util.function.Consumer

/*
 * 界面模糊/玻璃的 Compose 基础设施（#1136）。
 *
 * - 模糊库：`io.github.kyant0:backdrop`（Kyant0/AndroidLiquidGlass），不再手写位图模糊；
 * - 开关策略：「能用系统接口就用系统的」——默认跟随系统跨窗口模糊开关
 *   （`WindowManager.isCrossWindowBlurEnabled` + `addCrossWindowBlurEnabledListener` 实时监听），
 *   系统关掉时自动停用；用户仍可按位置手动覆盖（SettingsStore 的显式布尔值优先）。
 *
 * 注意 backdrop 的 `blur()` 依赖 Android 12（API 31）的 RenderEffect，低版本会静默退化成
 * 无模糊的表面色（不崩、不白屏）；设置页在低版本隐藏整组开关（见 SettingsStore）。
 */

/** 半屏卡片遮罩在模糊生效时的压暗层（比纯色兜底 0x88000000 轻，保留背景空间感）。 */
val BlurScrimDim: Color = Color(0x33000000)

/** 模糊不可用时的遮罩兜底（与 #1105 之前的纯色一致）。 */
val FallbackScrimDim: Color = Color(0x88000000)

/** 应用页面的遮罩：把 backdrop 依赖留在提供模糊背景的宿主这一侧。 */
@Composable
internal fun codaSheetScrim(backdrop: Backdrop?): Modifier {
    val blurEnabled = rememberBlurEffective(SettingsStore.KEY_BLUR_SHEET_SCRIM)
    if (!blurEnabled || backdrop == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        return Modifier.background(FallbackScrimDim)
    }
    val radius = rememberBlurRadiusPx()
    return Modifier
        .drawBackdrop(
            backdrop = backdrop,
            shape = { RectangleShape },
            effects = { blur(radius) },
        ).background(BlurScrimDim)
}

/**
 * 实时跟随系统跨窗口模糊开关。
 *
 * 监听器在离开组合时注销，避免泄漏；低版本恒为 false。
 */
@Composable
fun rememberSystemBlurEnabled(): State<Boolean> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(SettingsStore.get(context).isSystemBlurEnabled()) }
    DisposableEffect(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wm = context.getSystemService(WindowManager::class.java)
            val listener = Consumer<Boolean> { enabled -> state.value = enabled }
            wm?.addCrossWindowBlurEnabledListener(listener)
            onDispose { wm?.removeCrossWindowBlurEnabledListener(listener) }
        } else {
            state.value = false
            onDispose {}
        }
    }
    return state
}

/**
 * 某个位置的模糊/玻璃最终是否生效（用户显式覆盖优先，否则跟随系统开关）。
 *
 * 读取 [SettingsStore.blurRevision] 以便用户在设置页切换后立即重组生效。
 */
@Composable
fun rememberBlurEffective(key: String): Boolean {
    val context = LocalContext.current
    val store = remember(context) { SettingsStore.get(context) }
    val system = rememberSystemBlurEnabled().value
    val revision = store.blurRevision
    return remember(key, system, revision) { store.isBlurEffective(key, system) }
}

/** 当前模糊强度对应的模糊半径（像素）。 */
@Composable
fun rememberBlurRadiusPx(): Float {
    val context = LocalContext.current
    val store = remember(context) { SettingsStore.get(context) }
    // 读 blurRevision 以便切换模糊强度后立即重组（与 rememberBlurEffective 同口径）。
    val revision = store.blurRevision
    val index = remember(revision) { store.blurStrengthIndex }.coerceIn(SettingsStore.BLUR_STRENGTH_DP.indices)
    val density = LocalDensity.current.density
    return SettingsStore.BLUR_STRENGTH_DP[index] * density
}

/**
 * 玻璃/模糊表面修饰符。
 *
 * - 模糊生效：用 backdrop 把背后图层模糊后铺上表面色；开启玻璃时叠加高光描边；
 * - 模糊不可用（系统关了 / 低版本 / 没有 backdrop）：退回表面色，玻璃时保持半透明 + 高光。
 *
 * 内容（文字/图标）画在表面之上（drawBackdrop 先画 backdrop 与 onDrawSurface，再画 content）。
 */
@Composable
fun Modifier.codaGlassSurface(
    backdrop: Backdrop?,
    blurEnabled: Boolean,
    glassEnabled: Boolean,
    shape: Shape,
    surface: Color,
    blurRadiusPx: Float,
): Modifier {
    val canBlur = blurEnabled && backdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    if (!canBlur) {
        val base = this.background(surface.copy(alpha = if (glassEnabled) 0.72f else 1f), shape)
        return if (glassEnabled) {
            base.border(0.5.dp, Color.White.copy(alpha = 0.38f), shape)
        } else {
            base
        }
    }
    // backdrop 1.0.2 的 DrawBackdropNode 覆盖了 shouldAutoInvalidate = false（1.0.4 才移除，
    // 即 upstream「Fix drawing may not update」）：参数（blurRadiusPx / glassEnabled / shape /
    // surface）变化时 DrawBackdropElement.update 只更新 renderEffect 而不 invalidateDraw，
    // 画面可能不刷新直到别的失效。这里在 drawBackdrop 外层挂一个捕获这些参数的
    // drawWithContent（默认 shouldAutoInvalidate=true）：参数变化 → 重组 → 节点 update →
    // 自动 invalidateDraw 整条 draw 链，drawBackdrop 的 renderEffect 更新才被真正画出来。
    val invalidationParams = listOf(blurRadiusPx, glassEnabled, surface, shape, backdrop)
    return this
        .drawWithContent {
            // 列表只用于让 lambda 身份随参数变化（恒真判断保住捕获，不是业务条件）。
            if (invalidationParams.isNotEmpty()) drawContent()
        }.drawBackdrop(
            backdrop = backdrop!!,
            shape = { shape },
            effects = { blur(blurRadiusPx) },
            highlight = if (glassEnabled) ({ Highlight.Default }) else null,
            shadow = null,
            innerShadow = null,
            onDrawSurface = {
                drawRect(surface.copy(alpha = if (glassEnabled) 0.55f else 0.80f))
            },
        )
}
