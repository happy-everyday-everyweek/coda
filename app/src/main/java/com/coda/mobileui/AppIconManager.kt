package com.coda.mobileui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.coda.mobileui.core.AppLog

/**
 * 应用图标套件切换。
 *
 * 图标颜色跟随主色：0 号是“自动取色”的中性套件（黑底白角色，深色模式反转），
 * 1..8 号依次对应主色色板。切换方式是把对应的 activity-alias 设为启用、
 * 其余设为禁用——这是系统允许的、唯一能在运行期更换启动图标的方式。
 */
object AppIconManager {
    private val ALIASES =
        arrayOf(
            "LauncherAuto",
            "LauncherBlack",
            "LauncherBlue",
            "LauncherViolet",
            "LauncherGreen",
            "LauncherAmber",
            "LauncherRose",
            "LauncherTeal",
            "LauncherOrange",
        )

    /** 别名清单，测试与实现共用同一份顺序。 */
    internal val ALIAS_NAMES: List<String> = ALIASES.toList()

    /** 与 PackageManager 的 COMPONENT_ENABLED_STATE_* 取值一致，便于在 JVM 单测里断言。 */
    internal const val STATE_ENABLED = 1

    /** 见 [STATE_ENABLED]。 */
    internal const val STATE_DISABLED = 2

    private const val PREFS = "app_icon"
    private const val KEY_APPLIED = "appliedSlot"
    private const val TAG = "AppIcon"

    /**
     * 组件设置序列：先启用目标，再禁用其余。
     *
     * 顺序是有意义的——之前先禁用旧别名、再启用新别名，两步之间的空档里桌面上
     * 一个可用入口都没有，图标会闪一下甚至消失。
     */
    internal fun planFor(slot: Int): List<Pair<String, Int>> {
        val target = slot.coerceIn(0, ALIASES.size - 1)
        val plan = ArrayList<Pair<String, Int>>(ALIASES.size)
        plan += ALIASES[target] to STATE_ENABLED
        ALIASES.forEachIndexed { index, alias ->
            if (index != target) plan += alias to STATE_DISABLED
        }
        return plan
    }

    /**
     * 是否需要真的写组件状态。
     *
     * 每个页面创建都会走一次切换，而每次写入都会让启动器刷新图标。槽位没变、
     * 目标别名也仍处于启用状态时直接返回。
     */
    internal fun shouldSkip(
        slot: Int,
        applied: Int,
        targetEnabled: Boolean,
    ): Boolean = applied == slot && targetEnabled

    /**
     * 执行一次可能抛异常的组件查询/设置，失败时记下根因并返回 false。
     *
     * 三处调用点都要求「失败当作 false 继续走」，但**必须**把 Throwable 写进日志：
     * 清单缺失、SecurityException、设备策略拦截在现场只能靠日志区分，吞掉异常
     * 只剩一个 false 无法定位（#887）。收敛成一个辅助函数，避免三份拷贝再次
     * 各自演化——#887 正是因为 `apply()` 的两处漏了日志、只修了 `applyWith` 一处。
     *
     * [message] 用 lambda 传，只有真的失败时才拼字符串。
     *
     * `inline`：`applyWith` 里最多调用 9 次，内联后调用点不再为两个 lambda 各分配
     * 一个 Function 对象；函数体很小，内联代价可以忽略。
     *
     * 两个 lambda 都是 `crossinline`：允许内联但不能在调用方 lambda 里写非局部
     * `return`。否则调用方一旦写了，会直接从外层函数返回，整个
     * `runCatching → onFailure 记日志 → 默认 false` 管道被绕过，#887 要保证的
     * 「失败必记根因、必落 false」契约就被静默击穿。
     */
    private inline fun loggedOrFalse(
        crossinline message: () -> String,
        crossinline block: () -> Boolean,
    ): Boolean =
        runCatching(block)
            .onFailure { AppLog.e(TAG, message(), it) }
            .getOrDefault(false)

    /**
     * 按 [planFor] 逐个设置组件。
     *
     * 目标别名的启用排在最前面，但它**可能失败**（清单缺失、SecurityException）。
     * 启用没落地就继续禁用其余别名，会把桌面清成零入口——图标直接消失，
     * 正是「先启用后禁用」要防的事故（#817）。启用失败立即中止；
     * 禁用阶段单个失败只影响它自己，继续处理其余。
     */
    internal fun applyWith(
        slot: Int,
        set: (alias: String, state: Int) -> Boolean,
    ): Boolean {
        var allOk = true
        for ((alias, state) in planFor(slot)) {
            // 失败必须带上根因，见 [loggedOrFalse]。
            val ok = loggedOrFalse({ "设置组件 $alias 状态 $state 失败" }) { set(alias, state) }
            if (!ok) {
                allOk = false
                if (state == STATE_ENABLED) return false
            }
        }
        return allOk
    }

    /**
     * 启用第 slot 套图标（0=自动取色，1..8 对应色板顺序）。
     *
     * 整个「读偏好→写 9 步组件计划→记账」必须串行：并发两路不同槽位会把
     * 对方刚启用的目标又禁掉，可能落成桌面零入口（#817 同款事故），或留下
     * KEY_APPLIED 指向已禁用目标的坏记账、永久击穿 shouldSkip 快路径。
     * 单例对象上加 @Synchronized 代价最小（快路径只有一次 prefs 读加一次 binder 调）。
     */
    @Synchronized
    fun apply(
        context: Context,
        slot: Int,
    ) {
        // 清单里的 .Launcher… 按 namespace 展开；ComponentName 的包名才是当前渠道的 applicationId。
        val namespace = BuildConfig::class.java.name.substringBeforeLast('.')

        fun launcher(alias: String) = ComponentName(context, "$namespace.$alias")

        val manager = context.packageManager
        val target = slot.coerceIn(0, ALIASES.size - 1)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val targetComponent = launcher(ALIASES[target])
        // 读取当前状态失败（binder 拒绝、SecurityException 等）时按“未启用”处理，
        // 但必须把根因记进日志：否则与普通的“未启用”无从区分，重跑后现场仍无法定位。
        val targetEnabled =
            loggedOrFalse({ "读取目标别名启用状态失败（槽位 $target）" }) {
                isEnabled(manager, targetComponent)
            }
        if (shouldSkip(target, prefs.getInt(KEY_APPLIED, -1), targetEnabled)) return

        val allOk =
            applyWith(target) { alias, state ->
                val component = launcher(alias)
                manager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                // setComponentEnabledSetting 返回 void，对未声明或被策略拦截的组件可能静默失败；
                // 回读实际状态确认启用真正落地，避免误判成功后把其余别名全禁用（#817）。
                manager.getComponentEnabledSetting(component) == state
            }
        // 槽位是否记账只看目标别名有没有真正启用落地：非目标别名禁用失败（清单缺失、
        // 策略拦截）只留下一个重复入口，若因此永不记账，每次页面创建都会重跑 9 步计划、
        // 反复刷新启动器图标，而且永远不可能成功。
        val targetLanded =
            loggedOrFalse({ "回读目标别名启用状态失败（槽位 $target）" }) {
                manager.getComponentEnabledSetting(targetComponent) == STATE_ENABLED
            }
        if (targetLanded) {
            prefs.edit().putInt(KEY_APPLIED, target).apply()
            if (!allOk) {
                // 图标选择本身已生效，只是个别旧别名没禁掉：记日志即可，不回滚也不阻塞记账
                AppLog.w(TAG, "图标切换已生效，部分别名禁用未落地（槽位 $target）")
            }
        } else {
            // 目标启用没落地：不记为已应用，下次进入页面还会再试一次
            AppLog.w(TAG, "目标别名启用未落地，槽位 $target 不记为已应用")
        }
    }

    /**
     * 目标别名当前是否启用。
     *
     * 从未设置过的组件处于 COMPONENT_ENABLED_STATE_DEFAULT，此时以清单声明为准：
     * 只有 LauncherAuto 是 enabled="true"。
     * DISABLED_USER/DISABLED_UNTIL_USED 同样是禁用（用户或系统按住不放），
     * 不能落进 DEFAULT 分支被当成启用。
     */
    private fun isEnabled(
        manager: PackageManager,
        component: ComponentName,
    ): Boolean =
        when (manager.getComponentEnabledSetting(component)) {
            STATE_ENABLED -> true
            STATE_DISABLED -> false
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> component.className.endsWith(".${ALIASES.first()}")
            else -> false // 3 = DISABLED_USER、4 = DISABLED_UNTIL_USED
        }
}
