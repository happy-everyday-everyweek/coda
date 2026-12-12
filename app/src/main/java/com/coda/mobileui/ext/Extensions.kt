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
        // 只在真的有装载工作要发生时报警（OCR #945）：引擎已装载、分类也注册过时，
        // 下面两步都是廉价空操作，无条件 WARN 会把正常的 UI 访问也刷成噪声，
        // 反而看不出真正的漏网点。附带调用栈便于定位。
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        // loaded 传 lambda：只有真在主线程时才调用 engine.isLoaded()。isLoaded() 是
        // @Synchronized，后台线程（如 CodaApp 启动路径）本就用不到这个结果，急切求值
        // 会白白多一次监视器获取，后台扫描持锁时还可能成为阻塞点（OCR #945 low）。
        if (
            shouldWarnMainThreadLoad(
                onMainThread = onMain,
                registered = registered,
                loaded = { engine.isLoaded() },
            )
        ) {
            AppLog.w(
                TAG,
                "在主线程触发扩展装载，可能造成卡顿；调用栈：${android.util.Log.getStackTraceString(Throwable())}",
            )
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

/**
 * 是否该为主线程装载告警（OCR #945）。
 *
 * 只有「主线程 + 确实还有装载工作」才算漏网点：`registered` 为 false 时
 * `registerCategory` 可能补装载已扫描到的包（文件 IO + prepare），`loaded` 为 false 时
 * `ensureLoaded` 会整轮扫描磁盘。两者都为真时这两步都是廉价空操作，报警只会把正常的
 * UI 访问刷成噪声，真正的漏网调用点反而被淹没。
 *
 * 抽成纯函数是为了能在 JVM 单测里直接锁住这个门控条件（见 ExtensionsLoadWarningTest）：
 * 写在 `engine()` 里就只能靠源码文本断言，条件一改测试也不会失败。
 *
 * 刻意放在文件级而非 `object Extensions` 内部：单元测试直接调用本函数即可，不会触发
 * `Extensions` 对象的类初始化（其 `categories` 初始化器会引用 `TerminalCategory`），
 * 避免将来该对象初始化路径一旦引入 Android API，测试出现难以理解的 Android-stub 报错。
 *
 * [loaded] 收 lambda 而非布尔值：`engine.isLoaded()` 是 `@Synchronized`，传值会在后台线程
 * （用不到该结果）也急切求值、白白获取一次引擎监视器，后台扫描持锁时还可能阻塞。
 * lambda 让短路保持原有的「只在主线程求值」语义，同时仍可注入测试。
 */
internal fun shouldWarnMainThreadLoad(
    onMainThread: Boolean,
    registered: Boolean,
    loaded: () -> Boolean,
): Boolean = onMainThread && (!registered || !loaded())
