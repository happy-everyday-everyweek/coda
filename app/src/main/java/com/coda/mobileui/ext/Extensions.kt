package com.coda.mobileui.ext

import android.content.Context
import android.os.Looper
import com.coda.mobileui.core.AppLog

/**
 * 拓展系统入口。
 *
 * 分类在这里登记，引擎在这里完成首次装载。宿主（启动内核、设置页）统一走这里拿引擎，
 * 避免各处重复注册分类导致行为不一致。以后开放工作区分类时，只需在 [categories] 里加一项。
 */
object Extensions {
    private const val TAG = "Extensions"

    /** 当前开放的分类。顺序即装载与展示顺序。 */
    private val categories: List<ExtensionCategory> = listOf(TerminalCategory)

    /** 分类是否已注册过（OCR medium）：分类是编译期固定集合，进程内注册一次就够。 */
    @Volatile
    private var registered = false

    /** 取引擎并确保分类已注册、拓展已装载。 */
    fun engine(context: Context): ExtensionEngine {
        val engine = ExtensionEngine.get(context)
        // 主线程判断放在注册之前：分类注册在引擎已装载时会立刻补装载（文件 IO +
        // prepare），此时 isLoaded() 已为 true，装载后再判断会漏报；且 ensureLoaded
        // 持有引擎监视器，后台扫描未完成时主线程会整体阻塞。这里只留日志便于发现
        // 漏网的主线程调用点，启动路径仍走后台线程（见 CodaApp）。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            AppLog.w(TAG, "在主线程触发扩展装载，可能造成卡顿")
        }
        // 只在首个调用注册一次（OCR medium）：引擎是进程级单例，重复的 engine()/
        // terminal() 调用不必每次走 registerCategory 的引擎监视器；并发下两个线程
        // 同时越过标志也只是幂等地重复注册（引擎内部按 id 判重）。ensureLoaded
        // 必须保留每次调用：扫描失败时 loaded 保持 false，靠后续调用重试。
        if (!registered) {
            for (category in categories) engine.registerCategory(category)
            registered = true
        }
        engine.ensureLoaded()
        return engine
    }

    /** 终端分类的对外能力；没有可用终端拓展时为 null。 */
    fun terminal(context: Context): TerminalCapability? = engine(context).terminalCapability()
}
