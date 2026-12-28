package com.coda.mobileui.workspace

import android.widget.Toast
import androidx.compose.runtime.Composable
import com.coda.mobileui.ui.ComposeCodaSheet
import com.kyant.backdrop.backdrops.LayerBackdrop
import org.json.JSONObject
import kotlin.math.roundToInt

/** Bottom clearance is the maximum of navigation and visible IME, with a resource fallback. */
internal fun workspaceBottomInset(
    navigationPx: Int,
    imePx: Int,
    imeVisible: Boolean,
    fallbackPx: Int = 0,
): Int = maxOf(navigationPx, fallbackPx, if (imeVisible) imePx else 0)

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
 * 页面自己负责数据与界面（#1136 起界面是 Compose），容器只负责装配、切换与状态存取。
 * 逻辑仍在各页面类里，界面由 [Content] 以 Compose 渲染；页面用 Compose 状态保存界面
 * 需要的数据，逻辑方法改状态即可触发重组，不再手工增删视图。
 */
abstract class WorkspacePage(
    protected val host: WorkspaceActivity,
) {
    /** 种类标识，与 [WorkspaceTabs] 里的常量对应。 */
    abstract val kind: String

    /** 标签栏上的名称。 */
    abstract val title: String

    /** 页面内容（Compose）。容器只在当前标签上组合它。 */
    @Composable
    @Suppress("FunctionName")
    abstract fun Content(backdrop: LayerBackdrop)

    /** 标签页被切到前台。 */
    open fun onShown() {}

    /** 标签页被切到后台。 */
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

    // ------------------------------------------------------------ 工具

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

    protected fun toast(text: String) {
        Toast.makeText(host, text, Toast.LENGTH_SHORT).show()
    }

    /** 一张 Compose 版半屏卡片（#1136 起不再用旧 CodaSheet）。 */
    protected fun sheet(): ComposeCodaSheet = ComposeCodaSheet(host)
}
