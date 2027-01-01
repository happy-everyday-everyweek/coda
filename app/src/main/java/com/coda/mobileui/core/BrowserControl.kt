package com.coda.mobileui.core

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 浏览器控制：宿主侧的 WebView 引擎。
 *
 * 内核 agent 侧把浏览器动作编成 BrowserCommand，通过 ZCode Protocol 的反向请求
 * `interaction/browserList` 与 `interaction/browserExecute` 下发给宿主执行。
 * 本对象是这两个反向请求的宿主实现：用一个隐藏的 WebView 承载页面，
 * 通过 JS 注入完成快照、点击、填写、滚动等动作。
 *
 * 说明：快照/点击/填写/脚本求值等基于 DOM，可在隐藏状态下工作；
 * 截图依赖视图真实绘制，若环境无法绘制会返回结构化错误而不是崩溃。
 */
object BrowserControl {
    /** 元素引用的合法形状。热路径（click/fill/type/scroll）每次都要判，别每帧编译一遍。 */
    private val REF_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    private const val PREFS = "coda_browser_control"
    private const val BROWSER_ID = "coda-webview"
    private const val TAB_ID = "tab-1"
    private const val BACKEND_TYPE = "iab"
    private const val DEFAULT_VIEWPORT_WIDTH = 1080
    private const val DEFAULT_VIEWPORT_HEIGHT = 1920

    private val main = Handler(Looper.getMainLooper())

    /**
     * 反向请求全部排到这一条线程上执行。
     *
     * 以前每个请求各起一条线程，两次浏览器动作会同时改同一个 WebView、共享
     * generation/导航状态，表现为加载卡死或点错页面。串行化后语义与真实浏览器一致。
     */
    private val worker =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "coda-browser").apply { isDaemon = true }
        }

    // 这些字段在主线程（创建/销毁引擎）与 worker（命令执行）两条线程上读写，
    // 不加 @Volatile 的话 worker 可能长期读到旧引用（OCR high）。
    @Volatile
    private var web: WebView? = null

    /** 引擎世代：每次销毁/重建 +1，内核靠它识别旧引用是否已失效。 */
    @Volatile
    private var generation = 1

    @Volatile
    private var viewportWidth = DEFAULT_VIEWPORT_WIDTH

    @Volatile
    private var viewportHeight = DEFAULT_VIEWPORT_HEIGHT

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    /**
     * 页面加载完成的信号；主线程 onPageFinished 与等待方跨线程共享。
     *
     * pageLoaded 是共享的（OCR high）：上一次加载迟到的 onPageFinished 不能
     * 放走新导航的等待方，归属判定见 onPageFinished（startedToken/pendingUrl）。
     */
    @Volatile
    private var pageLoaded = CountDownLatch(0)

    /** 导航 token：navigate/reload 派发时 +1，onPageStarted 记下当时的值。 */
    @Volatile
    private var navToken = 0L

    /** 最近一次 onPageStarted 发生时的导航 token，用于判断完成回调的归属。 */
    @Volatile
    private var startedToken = -1L

    /** 当前导航的目标 URL（navigate=请求地址；reload=重载时的当前页）。 */
    @Volatile
    private var pendingUrl = ""

    /** WebView 的 url/title 只能在主线程读，这里在主线程写入、任意线程读缓存。 */
    @Volatile
    private var cachedUrl = ""

    @Volatile
    private var cachedTitle = ""

    // ------------------------------------------------------------ 开关与状态

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 默认开启：内核只有在宿主上报可用后端时才会暴露浏览器工具。 */
    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", true)

    fun setEnabled(
        ctx: Context,
        enabled: Boolean,
    ) {
        prefs(ctx).edit().putBoolean("enabled", enabled).apply()
        if (!enabled) destroyEngine()
    }

    /**
     * 引擎当前是否有实例（#1115）。
     *
     * 名字刻意不叫 Ready：引擎是懒启动的，false 是正常状态而不是错误，
     * 下一条命令会自己建。名字若读作「能不能用」，后来的调用方容易把
     * false 当成故障处理。
     *
     * 设置页的「引擎标识 · coda-webview」删掉之后，「开关开着、引擎却不在」
     * 这个状态就没有任何出口了：那种情况下每条命令都回 backend_unavailable。
     * 这里只暴露一个布尔，供开关副标题表达状态，不把实现细节（WebView）
     * 写回界面。
     *
     * 注意这是**当前**存活状态，不是「曾经起来过」：`detachActivity()` 与
     * `setEnabled(false)` 都会经 `destroyEngine()` 把 web 置空——旋转屏幕也是。
     * 而引擎是**懒启动**的：进设置页不会重建它（只有访问页面的命令会），所以副标题在「当前没有实例」时可能一直停在那里，
     * 而下一条命令照样能起来。因此调用方不该把 false 说成故障。
     */
    fun hasEngineInstance(): Boolean = web != null

    /** 统计页面数据（缓存、Cookie 等）。 */
    fun pageTitle(): String = cachedTitle

    fun currentUrl(): String = cachedUrl

    fun clearData(ctx: Context) {
        onMain {
            web?.clearCache(true)
            web?.clearHistory()
            android.webkit.CookieManager
                .getInstance()
                .removeAllCookies(null)
            android.webkit.WebStorage
                .getInstance()
                .deleteAllData()
        }
        prefs(ctx).edit().putBoolean("data_cleared", true).apply()
    }

    /** 主界面在 onResume 时把当前 Activity 交给引擎，供创建 WebView 与绘制使用。 */
    fun attachActivity(activity: Activity) {
        // activityRef/web 均为 @Volatile：主线程同步写，worker 立即可见，
        // 与在途命令的 engineOrNull/activityRef 读取保持一致（OCR high）。
        if (activityRef != null && activityRef?.get() !== activity) destroyEngine()
        activityRef = WeakReference(activity)
    }

    fun detachActivity(activity: Activity? = null) {
        if (activity != null && activityRef?.get() !== activity) return
        // 引擎挂在旧 Activity 的 android.R.id.content 上，只清引用不销毁
        // 会把整棵旧视图树泄漏掉（旋转必现），后续命令还会操作死 Activity 上的
        // WebView（#18）。这里一并销毁，下次 ensureEngineOn 会按新 Activity 重建。
        // activityRef 同步置空（@Volatile，主线程写）：尚未开始的命令立刻被
        // engineOrNull 拦成 backend_unavailable；已在 worker 上跑的命令至多
        // 拿着旧 view 引用跑到本条命令的内部超时为止，不会跨越整轮导航（OCR high）。
        activityRef = null
        destroyEngine()
    }

    // ------------------------------------------------------------ 反向请求入口

    /** 处理内核下发的浏览器反向请求；不属于本模块时返回 false。 */
    fun handleReverse(
        rt: CoreRuntime,
        id: Any,
        method: String,
        params: JSONObject,
    ): Boolean {
        if (method != "interaction/browserList" && method != "interaction/browserExecute") return false
        // 串行执行：浏览器同一时刻只能处理一个动作，并发请求会互相覆盖导航状态。
        // 旧协议不一定携带 generation，在排队前固定代际，防止旧命令为新 Activity 创建引擎。
        val queuedGeneration = generation
        worker.execute {
            val started = System.currentTimeMillis()
            val body =
                try {
                    if (method == "interaction/browserList") {
                        JSONObject().put("browsers", listBackends())
                    } else {
                        if (!params.has("browserGeneration")) params.put("browserGeneration", queuedGeneration)
                        execute(params, started)
                    }
                } catch (t: Throwable) {
                    if (method == "interaction/browserList") {
                        JSONObject().put("browsers", JSONArray())
                    } else {
                        errorResult(params, "execution_error", t.message ?: "浏览器执行失败", started)
                    }
                }
            rt.respond(id, body)
        }
        return true
    }

    // ------------------------------------------------------------ 后端列举

    private fun listBackends(): JSONArray {
        val ctx = activityRef?.get() ?: return JSONArray()
        if (!isEnabled(ctx)) return JSONArray()
        val browser =
            JSONObject()
                .put("id", BROWSER_ID)
                .put("generation", generation)
                .put("type", BACKEND_TYPE)
                .put("name", "Coda 内置浏览器")
                .put(
                    "capabilities",
                    JSONObject()
                        .put("browser", JSONArray().put(capability("navigate", "打开网址并等待加载")))
                        .put("tab", JSONArray().put(capability("snapshot", "读取页面可交互元素快照"))),
                ).put("metadata", JSONObject().put("platform", "android"))
        return JSONArray().put(browser)
    }

    private fun capability(
        id: String,
        description: String,
    ): JSONObject = JSONObject().put("id", id).put("description", description)

    // ------------------------------------------------------------ 命令执行

    private fun execute(
        params: JSONObject,
        started: Long,
    ): JSONObject {
        val cmd = params.optJSONObject("command") ?: JSONObject()
        val method = cmd.optString("method")
        val expected = params.optInt("browserGeneration", generation)
        val ctx = activityRef?.get()
        if (ctx == null || !isEnabled(ctx) || generation != expected) {
            return errorResult(params, "backend_unavailable", "内置浏览器未就绪，请先打开应用", started)
        }
        if (method.isEmpty()) {
            return errorResult(params, "execution_error", "缺少 command.method", started)
        }
        // 会阻塞等待页面的三条命令必须留在当前（后台）线程执行：
        // 放进 onMain 里等 onPageFinished，等于让主线程等自己，20 秒后必然 ANR。
        if (method == "navigate" || method == "reload" || method == "waitFor") {
            return executeBlocking(ctx, expected, method, cmd, params, started)
        }
        // runCommand 全程留在 worker 线程执行（OCR critical）：jsRaw 要同步等
        // evaluateJavascript 的回调，回调派发在主线程——若整条命令被搬上主线程，
        // latch.await 会卡死主线程直到 10 秒超时，UI 冻结且结果恒为 null。
        // 命令内部需要主线程的视图操作（pageState/capture/goBack 等）经
        // onMain/onMainGet 派发；JS 经 jsRaw 投递到主线程、在 worker 上等待。
        return try {
            runCommand(ctx, expected, method, cmd, params, started)
        } catch (t: Throwable) {
            errorResult(params, "execution_error", t.message ?: "浏览器执行失败", started)
        }
    }

    /** navigate / reload / waitFor：只在主线程做视图操作，等待部分留在后台线程。 */
    private fun executeBlocking(
        ctx: Activity,
        expected: Int,
        method: String,
        cmd: JSONObject,
        params: JSONObject,
        started: Long,
    ): JSONObject {
        when (method) {
            "navigate" -> {
                val url = cmd.optString("url")
                if (url.isEmpty()) return errorResult(params, "execution_error", "缺少 url", started)
                val view =
                    engineOrNull(ctx, expected)
                        ?: return errorResult(params, "backend_unavailable", "无法创建内置浏览器", started)
                val latch = CountDownLatch(1)
                val dispatched =
                    onMain {
                        navToken += 1
                        pendingUrl = url
                        pageLoaded = latch
                        cachedUrl = url
                        view.loadUrl(url)
                    }
                // 派发失败要如实报（OCR #819）：post 超时被撤时 loadUrl 根本没跑，
                // 再等 20s 报「页面加载超时」掩盖了真实原因。
                if (!dispatched) return errorResult(params, "execution_error", "主线程派发失败，未能发起加载", started)
                val loaded = latch.await(20, TimeUnit.SECONDS)
                if (!loaded) return errorResult(params, "timeout", "页面加载超时", started)
                val state = onMainGet { pageState(view) } ?: pageStateFallback()
                return okResult(params, started) { it.put("state", state) }
            }

            "reload" -> {
                val view =
                    engineOrNull(ctx, expected)
                        ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val latch = CountDownLatch(1)
                val dispatched =
                    onMain {
                        navToken += 1
                        pendingUrl = view.url ?: cachedUrl
                        pageLoaded = latch
                        view.reload()
                    }
                if (!dispatched) return errorResult(params, "execution_error", "主线程派发失败，未能发起重载", started)
                val loaded = latch.await(20, TimeUnit.SECONDS)
                if (!loaded) return errorResult(params, "timeout", "页面重新加载超时", started)
                val state = onMainGet { pageState(view) } ?: pageStateFallback()
                return okResult(params, started) { it.put("state", state) }
            }

            else -> {
                // waitFor：轮询在后台线程做，每次探测再由 jsRaw 投到主线程。
                val selector = cmd.optString("selector")
                val text = cmd.optString("text")
                val timeout = cmd.optInt("timeoutMs", 10000).coerceIn(200, 60000)
                val view =
                    engineOrNull(ctx, expected)
                        ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val deadline = System.currentTimeMillis() + timeout
                var found = false
                while (System.currentTimeMillis() < deadline) {
                    // 宿主已 detach 就停止轮询（OCR high）：引擎已销毁，
                    // 继续探测只会对着死 WebView 空转到超时。
                    if (activityRef?.get() !== ctx || web !== view) break
                    val probe =
                        when {
                            selector.isNotEmpty() -> "!!document.querySelector(${jsString(selector)})"
                            text.isNotEmpty() -> "document.body && document.body.innerText.indexOf(${jsString(text)}) >= 0"
                            else -> "true"
                        }
                    if (jsRaw(view, probe) == "true") {
                        found = true
                        break
                    }
                    Thread.sleep(200)
                }
                val state = onMainGet { pageState(view) } ?: pageStateFallback()
                return if (found) {
                    okResult(params, started) { it.put("state", state) }
                } else {
                    errorResult(params, "timeout", "等待条件未在限定时间内满足", started)
                }
            }
        }
    }

    private fun runCommand(
        ctx: Activity,
        expected: Int,
        method: String,
        cmd: JSONObject,
        params: JSONObject,
        started: Long,
    ): JSONObject {
        // 用块体而不是表达式体：分支里需要在参数不合法时提前返回，表达式体不允许 return。
        return when (method) {
            // 这三条会阻塞等待页面，统一由 executeBlocking 在后台线程处理，
            // 放到主线程里等 onPageFinished 会让主线程等自己，20 秒后 ANR。
            "navigate", "reload", "waitFor" -> {
                errorResult(params, "internal_error", "该命令应由 executeBlocking 处理", started)
            }

            "back" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                // WebView 的导航/URL/title 必须在主线程读写：runCommand 现在留在
                // worker（OCR critical），这些调用统一经 onMain/onMainGet 派发。
                val state =
                    onMainGet {
                        if (view.canGoBack()) view.goBack()
                        pageState(view)
                    } ?: pageStateFallback()
                okResult(params, started) { it.put("state", state) }
            }

            "forward" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val state =
                    onMainGet {
                        if (view.canGoForward()) view.goForward()
                        pageState(view)
                    } ?: pageStateFallback()
                okResult(params, started) { it.put("state", state) }
            }

            "snapshot" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val max = cmd.optInt("maxElements", 200).coerceAtLeast(1)
                val includeHidden = cmd.optBoolean("includeHidden", false)
                val raw = js(view, snapshotScript(max, includeHidden))
                if (raw == null) {
                    errorResult(params, "renderer_unreachable", "无法读取页面快照", started)
                } else {
                    okResult(params, started) { it.put("snapshot", JSONObject(raw)) }
                }
            }

            "click" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val ref = cmd.optString("ref")
                if (!isSafeRefValue(ref)) return errorResult(params, "invalid_ref", "ref 参数不合法", started)
                val script =
                    if (ref.isNotEmpty()) {
                        "(function(){var el=document.querySelector('[data-coda-ref=\"$ref\"]');if(!el)return 'missing';el.scrollIntoView({block:'center'});el.click();return 'ok';})()"
                    } else {
                        val x = cmd.optDouble("x", 0.0)
                        val y = cmd.optDouble("y", 0.0)
                        "(function(){var el=document.elementFromPoint($x,$y);if(!el)return 'missing';el.click();return 'ok';})()"
                    }
                val raw = jsRaw(view, script)
                if (raw == "missing") {
                    errorResult(params, "ref_not_found", "未找到目标元素", started)
                } else {
                    okState(params, started, view)
                }
            }

            "fill", "type" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val ref = cmd.optString("ref")
                if (!isSafeRefValue(ref)) return errorResult(params, "invalid_ref", "ref 参数不合法", started)
                val text = if (method == "fill") cmd.optString("value") else cmd.optString("text")
                val script =
                    if (ref.isNotEmpty()) {
                        "(function(){var el=document.querySelector('[data-coda-ref=\"$ref\"]');if(!el)return 'missing';el.focus();" +
                            "el.value=${jsString(text)};" +
                            "el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})()"
                    } else {
                        "(function(){var el=document.activeElement;if(!el)return 'missing';el.value=${jsString(text)};" +
                            "el.dispatchEvent(new Event('input',{bubbles:true}));return 'ok';})()"
                    }
                val raw = jsRaw(view, script)
                if (raw == "missing") {
                    errorResult(params, "ref_not_found", "未找到输入目标", started)
                } else {
                    okState(params, started, view)
                }
            }

            "press" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val key = cmd.optString("key")
                val script =
                    "(function(){var el=document.activeElement||document.body;" +
                        "var e={key:${jsString(key)},bubbles:true};" +
                        "el.dispatchEvent(new KeyboardEvent('keydown',e));" +
                        "if(e.key==='Enter'&&el.form&&el.form.requestSubmit)el.form.requestSubmit();" +
                        "el.dispatchEvent(new KeyboardEvent('keyup',e));return 'ok';})()"
                jsRaw(view, script)
                okState(params, started, view)
            }

            "scroll" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val ref = cmd.optString("ref")
                if (!isSafeRefValue(ref)) return errorResult(params, "invalid_ref", "ref 参数不合法", started)
                val script =
                    if (ref.isNotEmpty()) {
                        "(function(){var el=document.querySelector('[data-coda-ref=\"$ref\"]');if(!el)return 'missing';el.scrollIntoView({block:'center'});return 'ok';})()"
                    } else {
                        val x = cmd.optDouble("x", 0.0)
                        val y = cmd.optDouble("y", 0.0)
                        "(function(){window.scrollBy($x,$y);return 'ok';})()"
                    }
                jsRaw(view, script)
                okState(params, started, view)
            }

            "getState" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                okState(params, started, view)
            }

            "elementInfo" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val x = cmd.optDouble("x", 0.0)
                val y = cmd.optDouble("y", 0.0)
                val raw = js(view, elementInfoScript(x, y))
                if (raw == null || raw == "null") {
                    okResult(params, started) { }
                } else {
                    okResult(params, started) { it.put("element", JSONObject(raw)) }
                }
            }

            "evaluate" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                val expr = cmd.optString("expression")
                if (expr.isEmpty()) {
                    errorResult(params, "execution_error", "缺少 expression", started)
                } else {
                    val value =
                        jsValue(
                            view,
                            "(function(){try{return JSON.stringify($expr);}catch(e){return JSON.stringify('error: '+e.message);}})()",
                        )
                    okResult(params, started) { it.put("value", value ?: JSONObject.NULL) }
                }
            }

            "waitFor" -> {
                errorResult(params, "internal_error", "该命令应由 executeBlocking 处理", started)
            }

            "screenshot" -> {
                val view = engineOrNull(ctx, expected) ?: return errorResult(params, "backend_unavailable", "内置浏览器未就绪", started)
                // capture 里 view.draw/width/height 必须在主线程调（runCommand 在 worker，
                // OCR critical），经 onMainGet 派发；失败仍报 capability_unsupported。
                val png = onMainGet { capture(view) }
                if (png == null) {
                    errorResult(params, "capability_unsupported", "当前环境不支持页面截图", started)
                } else {
                    okResult(params, started) {
                        it.put("image", JSONObject().put("base64", png).put("mimeType", "image/png"))
                    }
                }
            }

            "capabilities" -> {
                okResult(params, started) {
                    it.put(
                        "value",
                        JSONObject()
                            .put("navigate", true)
                            .put("snapshot", true)
                            .put("click", true)
                            .put("fill", true)
                            .put("type", true)
                            .put("press", true)
                            .put("scroll", true)
                            .put("evaluate", true)
                            .put("screenshot", true)
                            .put("tabs", false)
                            .put("records", false)
                            .put("dialogs", false)
                            .put("drag", false),
                    )
                }
            }

            "list" -> {
                okResult(params, started) { it.put("tabs", JSONArray().put(tabSummary())) }
            }

            // ---- 会话簿记/环境类命令：与内核参考后端（packages/adapters/src/
            // browser/index.ts）保持同一口径，不再一律 ok 空转（OCR high）----
            // nameSession 在参考实现里就是纯确认（无宿主侧副作用），保留 ok。
            "nameSession" -> {
                okResult(params, started) { it.put("tab", tabSummary()) }
            }

            // 参考后端对 close/closeSession/finalize/finalizeTabs/markDeliverable/
            // markHandoff/turnEnded/browserVisibilitySet 一律 capability_unsupported。
            // 旧代码返回 ok 却什么都没做，调用方会误以为副作用已发生。
            "close", "closeSession", "finalize", "finalizeTabs", "markDeliverable",
            "markHandoff", "turnEnded", "browserVisibilitySet",
            -> {
                errorResult(params, "capability_unsupported", "当前内置浏览器不支持该命令：$method", started)
            }

            // 内核 facade 真实会调用（setViewportSize）：更新视口并应用到引擎视图。
            "browserViewportSet" -> {
                if (!cmd.has("width") || !cmd.has("height")) {
                    return errorResult(params, "execution_error", "缺少 width/height", started)
                }
                val width = cmd.optInt("width").coerceIn(200, 4096)
                val height = cmd.optInt("height").coerceIn(200, 4096)
                if (!applyViewport(width, height)) {
                    return errorResult(params, "timeout", "视口调整未应用到视图（主线程被占）", started)
                }
                okResult(params, started) { it.put("tab", tabSummary()) }
            }

            "browserViewportReset" -> {
                if (!applyViewport(DEFAULT_VIEWPORT_WIDTH, DEFAULT_VIEWPORT_HEIGHT)) {
                    return errorResult(params, "timeout", "视口重置未应用到视图（主线程被占）", started)
                }
                okResult(params, started) { it.put("tab", tabSummary()) }
            }

            // 视图常驻且透明覆盖（alpha=0，见 ensureEngineOn），无「可见性」可查：
            // 引擎在即视为可见，与 pageState/tabSummary 报告的状态一致。
            "browserVisibilityGet" -> {
                okResult(params, started) { it.put("value", web != null) }
            }

            // 参考实现（page-command.ts）：真实等待 timeoutMs 后返回 ok。
            // 不能一条 Thread.sleep 到底（OCR medium）：所有浏览器反向请求都串行在
            // worker 上，长睡会饿死 browserList/后续命令（连 cancelRequest 都排在
            // 它后面，无法抢占）。这里把上限压到 15s（低于内核 ~30s 单命令预算），
            // 超限直接报错而不是静默截断；等待切成 200ms 小片，detach/destroyEngine
            // （主线程）随片可中断，中断后如实报 cancelled 而不是假 ok。
            "playwrightWaitForTimeout" -> {
                if (!cmd.has("timeoutMs")) {
                    return errorResult(params, "execution_error", "缺少 timeoutMs", started)
                }
                val ms = cmd.optInt("timeoutMs")
                if (ms < 0) {
                    return errorResult(params, "execution_error", "timeoutMs 不能为负", started)
                }
                if (ms > 15000) {
                    return errorResult(params, "timeout", "等待时长超过内置浏览器单命令上限 15000ms", started)
                }
                var waited = 0
                // 引擎进入时就不存在不算「被中断」（OCR medium）：纯延迟命令照常等完。
                // 只有进入时存在、等待途中被销毁（detach/destroyEngine）才如实报 cancelled。
                val engineAliveAtEntry = web != null && activityRef?.get() != null
                while (waited < ms) {
                    if (engineAliveAtEntry && (web == null || activityRef?.get() == null)) {
                        return errorResult(params, "cancelled", "等待被中断：引擎已销毁", started)
                    }
                    val slice = minOf(200, ms - waited)
                    Thread.sleep(slice.toLong())
                    waited += slice
                }
                okResult(params, started) { }
            }

            "cancelRequest" -> {
                errorResult(params, "cancelled", "请求已取消", started)
            }

            else -> {
                errorResult(params, "capability_unsupported", "当前内置浏览器不支持该命令：$method", started)
            }
        }
    }

    // ------------------------------------------------------------ 结果构造

    /**
     * 带 pageState 的 ok 结果。runCommand 在 worker 线程上执行（OCR critical），
     * pageState 里的 view.url/title/canGoBack 只能在主线程读，统一经 onMainGet 派发；
     * 读取失败（主线程被占/引擎已销毁）退回 pageStateFallback 缓存（形状须是
     * pageState，内核 strict schema 拒绝 tabSummary 的多余键），不再拿线程异常糊脸。
     */
    private fun okState(
        params: JSONObject,
        started: Long,
        view: WebView,
    ): JSONObject {
        val state = onMainGet { pageState(view) } ?: pageStateFallback()
        return okResult(params, started) { it.put("state", state) }
    }

    private fun okResult(
        params: JSONObject,
        started: Long,
        fill: (JSONObject) -> Unit,
    ): JSONObject {
        val obj = JSONObject().put("ok", true)
        fill(obj)
        obj.put("meta", meta(params))
        obj.put("elapsedMs", System.currentTimeMillis() - started)
        return obj
    }

    private fun errorResult(
        params: JSONObject,
        code: String,
        message: String,
        started: Long,
    ): JSONObject =
        JSONObject()
            .put("ok", false)
            .put(
                "error",
                JSONObject().put("code", code).put("message", message).put("sideEffect", "none"),
            ).put("meta", meta(params))
            .put("elapsedMs", System.currentTimeMillis() - started)

    private fun meta(params: JSONObject): JSONObject =
        JSONObject()
            .put("browserUse", true)
            .put("backendType", BACKEND_TYPE)
            .put("browserId", params.optString("browserId").ifEmpty { BROWSER_ID })
            .put("browserGeneration", params.optInt("browserGeneration", generation))
            .put("openTabIds", JSONArray().put(TAB_ID))
            .put("tabId", TAB_ID)
            .put("currentUrl", cachedUrl)
            .put("lifecycle", "active")

    private fun pageState(view: WebView): JSONObject =
        JSONObject()
            .put("url", view.url ?: "")
            .put("title", view.title ?: "")
            .put("canGoBack", view.canGoBack())
            .put("canGoForward", view.canGoForward())
            .put("scrollX", 0)
            .put("scrollY", 0)
            .put("viewportWidth", viewportWidth)
            .put("viewportHeight", viewportHeight)

    /**
     * 主线程被占/引擎已销毁时的 pageState 兜底（OCR medium）。
     *
     * 内核用 strict 的 browserPageStateSchema 校验 state 字段：必须含
     * canGoBack/canGoForward，且拒绝 tabId/viewport/active/lifecycle 等多余键，
     * 所以这里不能复用 tabSummary()（形状不对，必被拒），只能按 pageState
     * 的键位用缓存字段拼一份可用状态。
     */
    private fun pageStateFallback(): JSONObject =
        JSONObject()
            .put("url", cachedUrl)
            .put("title", cachedTitle)
            .put("canGoBack", false)
            .put("canGoForward", false)
            .put("scrollX", 0)
            .put("scrollY", 0)
            .put("viewportWidth", viewportWidth)
            .put("viewportHeight", viewportHeight)

    private fun tabSummary(): JSONObject =
        JSONObject()
            .put("tabId", TAB_ID)
            .put("url", cachedUrl)
            .put("title", cachedTitle)
            .put("viewport", JSONObject().put("width", viewportWidth).put("height", viewportHeight))
            .put("active", true)
            .put("lifecycle", "active")

    /**
     * 更新视口并应用到引擎视图（已挂载则改 LayoutParams，未挂载则手工量布）。
     * 可在任意线程调用。返回是否真的应用到了视图：主线程被占/派发超时时
     * 状态字段虽已更新，但视图没有 resize，调用方须如实报错（OCR medium），
     * 否则 pageState/tabSummary 报的视口与视图实际尺寸不一致。
     */
    private fun applyViewport(
        width: Int,
        height: Int,
    ): Boolean {
        viewportWidth = width
        viewportHeight = height
        val view = web ?: return true
        val dispatched =
            onMain {
                val lp = view.layoutParams
                if (lp != null) {
                    lp.width = width
                    lp.height = height
                    view.layoutParams = lp
                } else {
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                    )
                    view.layout(0, 0, width, height)
                }
            }
        if (!dispatched) {
            AppLog.w("BrowserControl", "视口尺寸派发到主线程失败，视图未实际调整为 ${width}x$height")
            return false
        }
        return true
    }

    // ------------------------------------------------------------ 引擎管理

    /**
     * ref 是否可以直接拼进 JS 选择器。
     *
     * 内核生成的 ref 形如 `r1`；直接把任意字符串塞进 `[data-coda-ref="..."]` 里，
     * 一个引号就能闭合选择器并注入任意脚本。
     */
    private fun isSafeRefValue(ref: String): Boolean = ref.isEmpty() || REF_PATTERN.matches(ref)

    /** 列举、能力查询和 attach 不创建引擎。排队期间可能已旋转屏幕或关闭后重新开启。 */
    private fun engineOrNull(
        ctx: Activity,
        expected: Int,
    ): WebView? =
        onMainGet {
            if (activityRef?.get() !== ctx || generation != expected || ctx.isFinishing || ctx.isDestroyed || !isEnabled(ctx)) {
                null
            } else {
                web ?: ensureEngineOn(ctx)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureEngineOn(ctx: Activity): WebView? {
        return try {
            val view = WebView(ctx)
            view.settings.apply {
                javaScriptEnabled = true
                // agent 可以导航任意页面；关闭文件/内容访问，避免恶意页面读取私有目录。
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                domStorageEnabled = true
                databaseEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            view.isClickable = false
            view.isFocusable = false
            view.isLongClickable = false
            view.alpha = 0f
            // alpha=0 只是看不见，仍参与布局与命中测试，会吞掉用户点击（#227）。
            // 不能改 visibility：screenshot 与页面渲染都依赖它可见。
            // 改为把触摸事件全部交还给下层——监听器返回 false 且自身不可点击，
            // 事件不会被这个透明层消费。
            view.setOnTouchListener { _, _ -> false }
            // 不能 isEnabled=false（OCR #819）：dispatchTouchEvent 只对 ENABLED
            // 视图调 OnTouchListener，禁用后这层监听器根本不执行，是否吞点击
            // 全看 WebView.onTouchEvent 的实现细节。保持 enabled，靠不可点击 +
            // 监听器返回 false 把事件交还下层。
            view.isEnabled = true
            view.webViewClient =
                object : WebViewClient() {
                    override fun onPageStarted(
                        w: WebView,
                        url: String,
                        favicon: Bitmap?,
                    ) {
                        if (web !== w) return
                        // 记下本次开始加载时的导航 token：完成回调据此判断归属。
                        startedToken = navToken
                    }

                    override fun onPageFinished(
                        w: WebView,
                        url: String,
                    ) {
                        if (web !== w) return
                        // pageLoaded 是共享 latch（OCR high）：上一页迟到的完成回调
                        // 不能提前放行新换上的 latch，也不能污染缓存。只认两种完成事件：
                        // 1) 本次导航发起后才开始加载的页面（startedToken == navToken，
                        //    含重定向链的最终落地页）；
                        // 2) 落在目标 URL 上的完成事件（reload 不一定回调 onPageStarted）。
                        // 旧页面的迟到回调两者都不满足，缓存与 latch 都不动（OCR medium）：
                        // 否则 cachedUrl/cachedTitle 会被旧页面的 url/title 覆盖，
                        // tabSummary/pageStateFallback/meta().currentUrl 随后读到过期信息。
                        if (startedToken == navToken || url == pendingUrl) {
                            // url/title 只能在主线程读，这里顺手缓存给其它线程用。
                            cachedUrl = url
                            cachedTitle = w.title ?: ""
                            pageLoaded.countDown()
                        }
                    }
                }
            view.webChromeClient = WebChromeClient()
            val root = ctx.findViewById<android.view.ViewGroup>(android.R.id.content)
            if (root != null) {
                root.addView(
                    view,
                    android.view.ViewGroup.LayoutParams(viewportWidth, viewportHeight),
                )
            } else {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(viewportWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(viewportHeight, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, viewportWidth, viewportHeight)
            }
            web = view
            view
        } catch (_: Throwable) {
            null
        }
    }

    private fun destroyEngine() {
        onMain {
            try {
                (web?.parent as? android.view.ViewGroup)?.removeView(web)
                web?.destroy()
            } catch (_: Throwable) {
            }
            web = null
            cachedTitle = ""
            cachedUrl = ""
            navToken++
            startedToken = -1L
            pendingUrl = ""
            // 引擎没了，旧 generation 下的元素引用/页面状态一并作废（OCR medium）：
            // 递增后 browserList/meta 报出新值，内核据此识别旧 ref 已失效，
            // 不再把上个引擎的快照 ref 当成新引擎的来点击。
            generation += 1
        }
    }

    // ------------------------------------------------------------ JS 执行

    /** 同步执行 JS，返回去引号后的原始字符串；失败返回 null。 */
    private fun jsRaw(
        view: WebView,
        script: String,
    ): String? {
        var out: String? = null
        val latch = CountDownLatch(1)
        val run = {
            try {
                view.evaluateJavascript(script) { value ->
                    out = value
                    latch.countDown()
                }
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        // 主线程禁止走这条路（OCR critical）：evaluateJavascript 的回调也在主线程
        // 派发，在这里同步 await 等于让主线程等自己——必然等满 10 秒超时（ANR 风险），
        // 且调用方会把 null 当成功。改为直接派发、不等待，由主线程消息队列按序执行；
        // 同步语义由调用方（executeBlocking/waitFor）在 worker 线程保证。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                view.evaluateJavascript(script) { value -> out = value }
            } catch (_: Throwable) {
            }
            return null
        }
        main.post { run() }
        latch.await(10, TimeUnit.SECONDS)
        val raw = out ?: return null
        if (raw == "null" || raw == "undefined") return null
        val unquoted =
            try {
                JSONTokener(raw).nextValue()
            } catch (_: Throwable) {
                raw
            }
        return unquoted?.toString()
    }

    /** 同步执行返回 JSON 对象的 JS；失败返回 null。 */
    private fun js(
        view: WebView,
        script: String,
    ): String? {
        val raw = jsRaw(view, script) ?: return null
        return if (raw.startsWith("{")) raw else null
    }

    /** 同步执行返回任意值的 JS。 */
    private fun jsValue(
        view: WebView,
        script: String,
    ): Any? {
        val raw = jsRaw(view, script) ?: return null
        return try {
            JSONTokener(raw).nextValue()
        } catch (_: Throwable) {
            raw
        }
    }

    private fun snapshotScript(
        maxElements: Int,
        includeHidden: Boolean,
    ): String =
        """
        (function(){
          var out={url:location.href,title:document.title,elements:[],truncated:false};
          var sel='a,button,input,textarea,select,[role],[onclick],[contenteditable="true"]';
          var nodes=document.querySelectorAll(sel);
          var i=0;
          for(;i<nodes.length;i++){
            if(out.elements.length>=$maxElements){out.truncated=true;break;}
            var el=nodes[i];
            var r=el.getBoundingClientRect();
            if($includeHidden===false){
              var st=window.getComputedStyle(el);
              if(st.display==='none'||st.visibility==='hidden'){continue;}
              if(r.width===0&&r.height===0){continue;}
            }
            var ref='e'+(i+1);
            el.setAttribute('data-coda-ref',ref);
            var item={
              ref:ref,
              tag:el.tagName.toLowerCase(),
              role:el.getAttribute('role')||undefined,
              name:el.getAttribute('aria-label')||undefined,
              text:(el.innerText||el.value||'').slice(0,200),
              value:(el.value!==undefined&&el.value!==null)?String(el.value).slice(0,200):undefined,
              disabled:el.disabled===true,
              checked:el.checked===true,
              selector:'[data-coda-ref="'+ref+'"]',
              xpath:'',
              rect:{x:r.x,y:r.y,width:r.width,height:r.height},
              inViewport:(r.top>=0&&r.left>=0&&r.bottom<=window.innerHeight&&r.right<=window.innerWidth)
            };
            out.elements.push(item);
          }
          return JSON.stringify(out);
        })()
        """.trimIndent()

    private fun elementInfoScript(
        x: Double,
        y: Double,
    ): String =
        """
        (function(){
          var el=document.elementFromPoint($x,$y);
          if(!el)return 'null';
          var r=el.getBoundingClientRect();
          return JSON.stringify({
            ref:(el.getAttribute('data-coda-ref')||''),
            tag:el.tagName.toLowerCase(),
            text:(el.innerText||el.value||'').slice(0,200),
            selector:'',
            xpath:'',
            rect:{x:r.x,y:r.y,width:r.width,height:r.height},
            inViewport:true
          });
        })()
        """.trimIndent()

    private fun jsString(value: String): String = JSONObject.quote(value)

    private fun capture(view: WebView): String? =
        try {
            val w = if (view.width > 0) view.width else viewportWidth
            val h = if (view.height > 0) view.height else viewportHeight
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP).takeIf { it.length > 100 }
        } catch (_: Throwable) {
            null
        }

    /** 在主线程取值并返回；已经身处主线程时直接执行，避免自我等待。 */
    private fun <T> onMainGet(
        timeoutMs: Long = 30000,
        block: () -> T,
    ): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        // 与 onMain 同一套硬化（OCR #819）：超时要撤任务并留日志，
        // 不能把「没跑成」与「合法 null」混为一谈；结果经 latch 建立
        // happens-before，异常也要可见。
        val holder =
            java.util.concurrent.atomic
                .AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        val task =
            Runnable {
                try {
                    holder.set(block())
                } catch (e: Throwable) {
                    AppLog.w("BrowserControl", "主线程取值失败：${e.message ?: e.javaClass.simpleName}")
                } finally {
                    latch.countDown()
                }
            }
        main.post(task)
        val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            main.removeCallbacks(task)
            AppLog.w("BrowserControl", "主线程取值超时（${timeoutMs}ms）")
            return null
        }
        return holder.get()
    }

    /**
     * 在主线程执行并等待完成。返回是否真的等到执行结束（#223）。
     *
     * 旧实现丢弃 await 的返回值：超时后调用方收到 timeout，但已投递的 block
     * 仍会继续跑 runCommand，调用方无法区分「仍在运行」与「失败」。
     * 现在超时返回 false，并尝试把尚未开始的任务从队列里撤掉。
     */
    private fun onMain(
        timeoutMs: Long = 30000,
        block: () -> Unit,
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return true
        }
        val latch = CountDownLatch(1)
        val started =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val task =
            Runnable {
                started.set(true)
                try {
                    block()
                } catch (e: Exception) {
                    AppLog.w("BrowserControl", "主线程任务失败：${e.message ?: e.javaClass.simpleName}")
                } finally {
                    latch.countDown()
                }
            }
        main.post(task)
        val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            // 还没开始就撤掉；已经在跑的无法中断，只能如实告知调用方「可能仍在运行」。
            main.removeCallbacks(task)
            AppLog.w("BrowserControl", "主线程任务超时（${timeoutMs}ms），已开始=${started.get()}")
        }
        return done
    }
}
