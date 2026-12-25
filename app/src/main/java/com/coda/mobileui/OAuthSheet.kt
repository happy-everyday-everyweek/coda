package com.coda.mobileui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.OAuthLogin
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.ProxyHost
import com.coda.mobileui.core.ZController
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.OAuthHint
import com.coda.mobileui.ui.OAuthParagraph
import com.coda.mobileui.ui.OAuthPillButton
import com.coda.mobileui.ui.ProgressLog
import com.coda.mobileui.ui.ProgressLogState
import com.coda.mobileui.ui.SettingsList

/**
 * 授权登录面板（Compose 版，#1136）。
 *
 * 三步：免责声明 → 授权 → 确认。八家供应商共用这一套流程，差别只在授权这一步呈现什么
 * （注册表里的 flow 决定）和向哪个插件要模型清单，其余完全一致。
 *
 * 授权页一律在应用内打开，而且每次打开前清掉 Cookie 与站点数据。上游靠登录态区分账号，
 * 共用 Cookie 会让后登的号顶掉先登的，多账号就纳不进来——这是要多批账号的关键。
 *
 * 界面全部由 Compose 状态驱动（[step] / [phase] / 各数据字段），卡片是
 * [ComposeCodaSheet]；应用内授权页仍是一个真正的 `WebView`，通过 `AndroidView`
 * 嵌在卡片内容里——它是浏览器引擎，不是可替换的控件。
 */
class OAuthSheet(
    private val host: BaseActivity,
    private val provider: OAuthProviders.Provider,
    /** 账号成功落盘后回调，用来让上游列表刷新。 */
    private val onAdded: (() -> Unit)? = null,
) {
    /** 自己 new 的卡片（show() 路径）。 */
    private val sheet = ComposeCodaSheet(host)

    /**
     * 当前承载本流程的卡片。
     *
     * 平时是自己 new 的 [sheet]；attachTo 复用别的卡片时指过去，
     * 让流程内的关闭/重建作用在真正的宿主上。
     */
    private var hostSheet: ComposeCodaSheet = sheet
    private val main = Handler(Looper.getMainLooper())

    /**
     * 已经挂过关闭清理的那张卡：navigate 换页不会清 onDismiss 链，来回换页会重复挂。
     * 记的是卡片而不是布尔旗标：一旦将来对第二张卡再走 bindStepPage，布尔旗标会跳过注册，
     * 那张卡关闭时 teardown 不执行（与旧 CodaSheet 的 OAuthSheet 同口径）。
     */
    private var teardownOn: ComposeCodaSheet? = null

    /** 授权步的子状态。 */
    private enum class AuthorizePhase {
        /** 正在装网关 / 发起登录：显示进度日志。 */
        PROGRESS,

        /** 失败/超时的空闲页：只展示原因，等用户点按钮重新发起。 */
        IDLE,

        /** 会话已就绪：展示设备码 / 授权地址，或应用内授权页。 */
        READY,
    }

    // ------------------------------------------------------------ Compose 状态
    // 界面由这些状态驱动：主线程写、组合里读。后台线程只经 main.post 回来写。

    /** 当前步骤：0 免责声明、1 授权、2 确认。 */
    private var step by mutableStateOf(0)
    private var phase by mutableStateOf(AuthorizePhase.PROGRESS)

    /** 网关准备失败：授权步给出「重新准备网关」入口（对应旧版列里的按钮）。 */
    private var prepareFailed by mutableStateOf(false)

    /** 当前进度日志面板（准备网关时创建；授权成功后收起）。 */
    private var progress by mutableStateOf<ProgressLogState?>(null)
    private var session by mutableStateOf<OAuthLogin.Session?>(null)
    private var authorized by mutableStateOf(false)

    /** 确认步的状态行文字。 */
    private var statusText by mutableStateOf("")
    private var models by mutableStateOf<List<String>>(emptyList())

    /** 应用内授权页地址；非空表示正在展示 WebView。 */
    private var webUrl by mutableStateOf<String?>(null)

    /** 清理浏览器数据超时：未加载授权页，给重试入口（旧版 openInWebView 的兜底）。 */
    private var webTimedOut by mutableStateOf(false)

    /** 授权页代际：重试时自增，让 AndroidView 换一个新的 WebView 实例。 */
    private var webGen by mutableStateOf(0)

    /**
     * CodeBuddy 的国内版 / 国际版。
     *
     * workbuddy2api 的 realm 是**账号级**的：global 走 workbuddy.ai，
     * cn 走 copilot.tencent.com。同一个网关里可以同时挂两边账号，
     * 所以每次登录单独选，不能按 provider.id 定死（那会让 intl 账号只能从
     * workbuddy-ai 这个渠道进，两个 provider 又共用同一个网关端口）。
     *
     * 非 CodeBuddy 平台不显示这一步。
     */
    private var realm by mutableStateOf("cn")

    /** 卡片主按钮的当前文案与回调：只在真的变化时才重建页面（见 [setPrimary]）。 */
    private var primaryText = "继续"
    private var primaryBlock: (ComposeCodaSheet) -> Unit = {}

    // 稳定的回调实例：ComposeCodaSheet 的 PageSpec 用相等性判断是否换页，
    // 每次新建 lambda 会让内容区（含授权 WebView）被重新组合。
    private val primaryContinue: (ComposeCodaSheet) -> Unit = { self -> onPrimary(self) }
    private val primaryCancel: (ComposeCodaSheet) -> Unit = { self -> self.dismiss() }
    private val primaryRetryPrepare: (ComposeCodaSheet) -> Unit = { startAuthorize() }
    private val primaryRestartLogin: (ComposeCodaSheet) -> Unit = { rebuild() }

    /** 三步共用的内容块（同一实例，状态驱动）。 */
    private val stepContent: @Composable ColumnScope.() -> Unit = { StepContent() }

    private var polling = false
    private var webView: WebView? = null

    /** onCreateWindow 产生的弹窗：teardown 时统一销毁（OCR #820）。 */
    private val popupWebViews = mutableListOf<WebView>()

    @Volatile
    private var closed = false

    /** 「完成」的落库进行中：补取模型清单期间重复点击只处理一次。 */
    private var committing = false
    private var pollTick: Runnable? = null

    private var cookiesCleared = false
    private var cookieFallback: Runnable? = null

    /** openInWebView 的轮次号：重试时前进，旧一轮的清理回调/兜底据此全部失效。 */
    private var webViewEpoch = 0

    /**
     * 授权步的轮次号：每次进入（含重试/重新准备）都前进，让上一轮
     * prepare/begin 的 main.post 回调全部失效——旧回调只查 closed，会把过期
     * 进度/会话写进新一轮的界面，造成竞争网关会话与重复/串行 UI。
     */
    private var authorizeEpoch = 0

    /**
     * 本流程启动过的后台线程（prepare/begin/poll/modelsFor）。
     *
     * 裸 daemon 线程在卡片关闭后还会继续跑网络请求、甚至替插件建好登录会话，
     * 并一直握着 host 的引用（OCR medium/performance）。收在字段里，teardown
     * 统一 interrupt——注意这只是尽力而为：阻塞在 socket 读上的同步请求不响应
     * 中断，真正的收口靠 `closed` 标志丢弃迟到的 main.post；结束后线程自行
     * 出列，设备码轮询每 2 秒一个也不会堆积。
     */
    private val workers = mutableListOf<Thread>()

    private val needsRealm: Boolean
        get() = OAuthProviders.usesWorkBuddyGateway(provider.id)

    /** 当前登录流程的代际：关闭回调只在仍是同一代时生效，旧一代的 teardown 不会作废新一轮流程。 */
    private var flowGen = 0

    /** 每轮登录开始时复位会话级状态：同一个实例关闭（closed=true）后再 show/attachTo 复用时不能沿用旧状态。 */
    private fun resetFlow() {
        flowGen++
        closed = false
        step = 0
        phase = AuthorizePhase.PROGRESS
        prepareFailed = false
        progress = null
        session = null
        authorized = false
        statusText = ""
        models = emptyList()
        webUrl = null
        webTimedOut = false
        realm = "cn"
        polling = false
        committing = false
        cookiesCleared = false
        authorizeEpoch++
        webViewEpoch++
        pollTick?.let { main.removeCallbacks(it) }
        pollTick = null
        cookieFallback?.let { main.removeCallbacks(it) }
        cookieFallback = null
        // 上一轮的阻塞请求线程还在等网络：先打断再清，别让它们挂着（OCR low）。
        for (thread in workers) thread.interrupt()
        workers.clear()
        teardownOn = null
    }

    fun show() {
        hostSheet = sheet
        resetFlow()
        primaryText = "继续"
        primaryBlock = primaryContinue
        sheet.bindStepPage()
        sheet.show()
    }

    /**
     * 把登录流程挂到一张已经打开的 Compose 卡片上（平台选择器点选后走这里）。
     *
     * 复用同一个卡片容器，避免"关选择器 → 弹登录卡"的中间空档。
     */
    fun attachTo(target: ComposeCodaSheet) {
        hostSheet = target
        resetFlow()
        primaryText = "继续"
        primaryBlock = primaryContinue
        target.navigate { bindStepPage() }
    }

    /**
     * 当前这一步在卡片上长什么样（#1097）。
     *
     * show 与 attachTo 共用同一份描述：站点选择这类子页换回主流程时也用它复原，
     * 三处各写一遍必然会有一步漏掉按钮或关闭回调。
     */
    private fun ComposeCodaSheet.bindStepPage() {
        title("添加 ${provider.name}")
        subtitle(provider.vendor)
        content(stepContent)
        primaryAction(primaryText, primaryBlock)
        secondaryAction("取消", primaryCancel)
        // onDismiss 是叠加链、navigate 也不清空它：站点选择来回换页会每次再挂一条。
        // 同一张卡只注册一次（teardownOn 标识；换一轮流程时 resetFlow 清空）。
        if (teardownOn !== this) {
            teardownOn = this
            val gen = flowGen
            onDismiss { if (gen == flowGen) teardown() }
        }
    }

    // ---------------------------------------------------------------- 三步

    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun StepContent() {
        when (step) {
            0 -> DisclaimerStep()
            1 -> AuthorizeStep()
            else -> ConfirmStep()
        }
    }

    /** 第一步：说清凭据存哪、请求经过谁、多账号怎么互不干扰，用户同意再继续。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun DisclaimerStep() {
        OAuthParagraph(
            "接入方式",
            "登录由本机网关完成，凭据只保存在本机应用私有目录，不会上传到我们的任何服务器。" +
                "模型请求经本机网关转发到 ${provider.vendor} 的官方接口。",
        )
        OAuthParagraph(
            "你需要知道",
            "使用该账号需遵守 ${provider.vendor} 的服务条款。自动化登录与多账号使用" +
                "可能触发对方的风控策略，风险由使用者自行承担。",
        )
        OAuthParagraph(
            "关于多账号",
            "每次登录都在独立的浏览器会话里进行，互不干扰，可以连续添加多个账号。",
        )
        // CodeBuddy 有国内站与国际站两套账号体系，且**同一个网关里可以同时挂两边**。
        // 所以这里让用户按这一批要加的号来选，而不是按渠道名定死。
        if (needsRealm) {
            OAuthParagraph(
                "账号归属",
                "下面选这次要登录的是国内版还是国际版。两者是不同的站点与账号体系，" +
                    "可以先后各加几个，池子里会同时存在。",
            )
            // 这一行直接用当前站点当主标题：原来「登录站点」是标题、站点名是副标题，
            // 副标题比标题更有信息量，反过来显示更省一行。
            SettingsList(
                rows =
                    listOf(
                        SettingRow.Value(
                            if (realm == "global") REALM_GLOBAL else REALM_CN,
                            "",
                            "pick_realm",
                        ),
                    ),
                modifier = Modifier.fillMaxWidth(),
                listener = realmListener { openRealmPicker() },
                horizontalInset = 0.dp,
            )
        }
    }

    /** 第二步：装宿主与插件、发起登录，然后按插件给的形态呈现。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun AuthorizeStep() {
        when (phase) {
            AuthorizePhase.PROGRESS -> {
                val panel = progress
                if (panel != null) ProgressLog(panel)
                if (prepareFailed) {
                    OAuthPillButton("重新准备网关") { startAuthorize() }
                }
            }

            AuthorizePhase.IDLE -> {
                val panel = progress
                if (panel != null) ProgressLog(panel)
                OAuthPillButton("重新准备网关") { startAuthorize() }
            }

            AuthorizePhase.READY -> {
                AuthorizeReady()
            }
        }
    }

    /** 授权步的会话就绪页：设备码 / 授权地址 / 应用内授权页三态。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun AuthorizeReady() {
        val current = session ?: return
        val url = webUrl
        when {
            webTimedOut -> {
                // 极端情况下系统不回调 Cookie 清理（OCR #820）：兜底只提示重试，
                // 不能带着旧 Cookie 直接建页加载——那正是要防的串号。
                OAuthHint("清理浏览器数据超时，为避免登录到上一个账号，未加载授权页。")
                OAuthPillButton("重试") { openInWebView(resolveAuthUrl(current.authUrl)) }
            }

            url != null -> {
                OAuthHint("完成授权后返回，这一步会自动继续")
                AuthorizeWebView(url, webGen)
            }

            else -> {
                if (current.userCode.isNotEmpty()) {
                    Text(
                        text = current.userCode,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 28.sp,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                        letterSpacing = 0.2.em,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp),
                    )
                    OAuthHint("打开下面的页面，输入这串代码完成授权")
                }
                if (current.authUrl.isEmpty()) {
                    OAuthHint("插件没有返回授权地址，请稍后重试")
                } else {
                    // 显示补全后的绝对地址：上游给的是相对路径，直接显示会在排查时误导人
                    // （看起来像文件路径）。真正要让用户看的是 WebView 会加载的那个。
                    val shownUrl = resolveAuthUrl(current.authUrl)
                    SelectionContainer {
                        Text(
                            text = shownUrl,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                    OAuthPillButton("在应用内打开授权页") { openInWebView(shownUrl) }
                }
            }
        }
    }

    /** 第三步：向网关要可用模型，确认账号真的能用。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun ConfirmStep() {
        OAuthParagraph("授权成功", "正在确认账号可用的模型…")
        Text(
            text = statusText,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
        )
        if (models.isNotEmpty()) {
            Text(
                text = models.joinToString("、"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }

    /** 应用内授权页：WebView 是真正的浏览器引擎，只能用 AndroidView 嵌进 Compose。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun AuthorizeWebView(
        url: String,
        generation: Int,
    ) {
        val screenPx = host.resources.displayMetrics.heightPixels
        val heightDp = with(LocalDensity.current) { screenPx.toDp() }
        key(generation) {
            AndroidView(
                factory = { ctx ->
                    createWebView(ctx, url).also { webView = it }
                },
                modifier = Modifier.fillMaxWidth().height(heightDp),
                onRelease = { view ->
                    if (webView === view) webView = null
                    // destroy 的契约要求 WebView 已脱离视图系统：先摘掉再销毁。
                    (view.parent as? ViewGroup)?.removeView(view)
                    runCatching {
                        view.stopLoading()
                        view.destroy()
                    }
                },
            )
        }
    }

    // ---------------------------------------------------------------- 授权流程

    /** 进入授权步：装网关、发起登录，按结果推进到 READY 或失败提示。 */
    private fun startAuthorize() {
        // 轮次号：每次进入（含重试/重新准备）都前进，让上一轮 prepare/begin 的
        // main.post 回调全部失效——旧回调只查 closed，会把过期进度/会话写进
        // 新一轮的界面，造成竞争网关会话与重复/串行 UI（OCR high）。
        val round = ++authorizeEpoch
        // 重试先清掉旧授权页：旧 WebView 由 AndroidView 的 onRelease 销毁，
        // 不能留在新一轮里继续跑（先停加载，避免它在淡出期间还回调导航）。
        webView?.stopLoading()
        webUrl = null
        webTimedOut = false
        prepareFailed = false
        phase = AuthorizePhase.PROGRESS
        session = null
        // 重试/重新准备时旧轮询必须停掉：session 已清空，旧 tick 会因 session==null 直接
        // return 而 polling 仍为 true，之后 begin 成功时 startPolling() 被 if (polling) 挡住，
        // 轮询永远不恢复（OCR medium）。
        polling = false
        // 网关准备过程会连续报很多步（装配环境 → 释放二进制 → 校验 → 启动 → 探活），
        // 改用日志面板：每步追加一行，配一条来回跑的进度线表示还在动。
        val panel = ProgressLogState()
        progress = panel
        panel.append("准备网关：${provider.name}", emphasis = true)
        val realmNow = realm

        // 装二进制、装插件、起进程都要几秒，放后台，回来再画授权信息。
        spawnWorker {
            // 把最后一条进度记下来：失败时它就是真实原因，不能再盖成一句笼统的提示。
            val lastStep = arrayOf("")
            // prepare 抛异常也走统一收口（OCR high）：不接住线程就死在
            // main.post 之前，界面停在没有失败提示也没有重试按钮的状态。
            val ok =
                try {
                    OAuthLogin.prepare(host, provider) { text ->
                        lastStep[0] = text
                        main.post { if (!closed && round == authorizeEpoch) progress?.append(text) }
                    }
                } catch (e: Throwable) {
                    lastStep[0] = "准备异常：${e.message ?: e.javaClass.simpleName}"
                    false
                }
            main.post {
                if (closed || round != authorizeEpoch) return@post
                val p = progress
                if (!ok) {
                    // 之前这里硬编码「请检查网络后重试」，把真实原因盖掉了。网关与插件都已随包
                    // 内置、不再联网，这类失败基本与网络无关，必须显示具体卡在哪一步。
                    val reason = ProxyHost.lastError ?: lastStep[0].ifEmpty { "未知原因" }
                    p?.finish()
                    p?.append("网关启动失败：$reason", emphasis = true)
                    // 失败后主按钮改成重试，用户不必关闭卡片重来。
                    prepareFailed = true
                    setPrimary("重试", primaryRetryPrepare)
                    return@post
                }
                p?.append("网关已就绪", emphasis = true)
                // begin() 内部要发 HTTP 请求（面板 /panel/api/login/start），
                // 不能在主线程调，否则抛 NetworkOnMainThreadException。
                spawnWorker {
                    val reasonHolder = arrayOfNulls<String>(1)
                    // begin 抛异常同样要收口（OCR high）：这里不接住的话
                    // main.post 不执行，进度面板停在「网关已就绪」没有下文。
                    val started =
                        try {
                            OAuthLogin.begin(host, provider, realmNow)
                        } catch (e: Throwable) {
                            reasonHolder[0] = e.message ?: e.javaClass.simpleName
                            null
                        }
                    val reason = reasonHolder[0] ?: OAuthLogin.lastBeginError
                    main.post {
                        if (closed || round != authorizeEpoch) return@post
                        session = started
                        if (started == null) {
                            polling = false
                            // 不再只说「请重试」：panelJson 里已经把状态码、响应体、
                            // 或者「字段缺失」这类具体原因记进 lastBeginError。
                            val text =
                                if (reason.isNullOrEmpty()) {
                                    "无法发起授权，请重试"
                                } else {
                                    "无法发起授权：$reason"
                                }
                            p?.finish()
                            p?.append(text, emphasis = true)
                            AppLog.d("OAuthSheet", "begin failed: $reason provider=${provider.id} realm=$realmNow")
                            // 与网关准备失败的终态同一口径：给出重试入口，否则底部主按钮仍是
                            // 之前的文案，点下去只会提示「请先完成授权」，没有可恢复路径。
                            prepareFailed = true
                            setPrimary("重试", primaryRetryPrepare)
                        } else {
                            // 授权链接要占满这一页，日志面板收起来只留一句结论。
                            p?.finish()
                            progress = null
                            // 重试成功后把主按钮从「重试」恢复成「继续」（OCR #820）：
                            // 否则授权进行中点底栏会再跑一轮 prepare/begin，
                            // 换掉 session，用户正在完成的授权页随之作废。
                            setPrimary("继续", primaryContinue)
                            phase = AuthorizePhase.READY
                            startPolling()
                        }
                    }
                }
            }
        }
    }

    /**
     * 应用内打开授权页。
     *
     * 先清 Cookie 与站点数据再加载：这一次登录不带上一批账号的登录态，
     * 连续添加多个账号才不会被互相顶掉。
     */
    private fun openInWebView(url: String) {
        // 重试要严格串行化：进入新一轮前先摘掉上一轮的兜底、并让轮次号前进——
        // 上一轮挂着的 removeAllCookies 回调没法取消，回来时对照轮次号就会空转，
        // 不会再用自己的 build() 抢界面（否则同一张卡片里会同时出现两个 WebView）。
        // cookiesCleared 是实例字段且只被置 true：不复位的话，新一轮的兜底会被
        // 上一轮残留的 true 短路，清理回调再不来就成了无提示的静默挂起。
        cookieFallback?.let { main.removeCallbacks(it) }
        cookieFallback = null
        cookiesCleared = false
        webTimedOut = false
        webUrl = null
        val epoch = ++webViewEpoch
        var built = false

        fun build() {
            if (built || closed || epoch != webViewEpoch) return
            built = true
            webGen++
            webUrl = url
        }

        val cookies = CookieManager.getInstance()
        // 必须等清理回调再加载页面，否则第一次请求可能还带着上一个账号的 Cookie。
        // 存储在 API 33+ 只清授权站点（deleteOrigin），低版本没有这个 API 只能
        // 回落全量 deleteAllData（宁多清，不留上一账号的站点数据）。
        // Cookie 这层没有按站点清除的 API（CookieManager 只有全局
        // removeAllCookies），只能保持全局清——这是平台限制，
        // 浏览器引擎页面登录态会跟着被清掉。
        val parsed = runCatching { android.net.Uri.parse(url) }.getOrNull()
        // WebStorage 的 origin 是 scheme://host:port 形式：网关走非默认端口
        // （http://127.0.0.1:8317），不带端口就匹配不到，等于没清。
        // host 取不到时拼不出合法 origin，此时只走下面的全量回落。
        val origin =
            parsed
                ?.host
                ?.takeIf { it.isNotEmpty() }
                ?.let { h ->
                    val port = parsed.port
                    "${parsed.scheme ?: "https"}://$h" + if (port != -1) ":$port" else ""
                }.orEmpty()
        cookies.removeAllCookies {
            runCatching {
                // API 33+ 按站点清理；拼不出 origin 或低版本没有 deleteOrigin 时
                // 回落全量 deleteAllData——宁多清也不能留着上一账号的站点存储
                // （串号正是这段要防的），「清不了」不算安全的退化路径。
                if (origin.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    WebStorage.getInstance().deleteOrigin(origin)
                } else {
                    WebStorage.getInstance().deleteAllData()
                }
            }
            main.post {
                if (epoch != webViewEpoch) return@post
                cookiesCleared = true
                cookieFallback?.let { main.removeCallbacks(it) }
                cookieFallback = null
                build()
            }
        }
        // 极端情况下系统不回调（OCR #820）：兜底只提示重试，不能带着旧 Cookie
        // 直接建页加载——那正是这次重写要防的串号。Runnable 记下来供 teardown 摘除。
        val fallback =
            Runnable {
                if (closed || epoch != webViewEpoch || cookiesCleared || built) return@Runnable
                webUrl = null
                webTimedOut = true
            }
        cookieFallback = fallback
        main.postDelayed(fallback, 1_500)
    }

    /** 建授权页 WebView：桌面 UA、弹窗接管、相对地址补全、TRAE 回调截获。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        context: Context,
        url: String,
    ): WebView =
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.domStorageEnabled = true
            // window.open 只有在开启多窗口支持后才会回调 onCreateWindow。
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            CookieManager.getInstance().setAcceptCookie(true)
            // 授权页一律用桌面端 UA。
            //
            // 这些 OAuth 授权页都是为桌面浏览器设计的：TRAE 的链接里甚至写死了
            // x_device_type=windows、x_app_type=stable（照抄 Electron 客户端）。
            // 用 WebView 默认的移动端 UA 时，页面会按移动端渲染，与服务端认定的
            // 设备类型对不上，登录控件、跳转行为都可能跟着变。
            // 统一成桌面 Chrome，所有供应商共用一套预期。
            settings.userAgentString = DESKTOP_UA
            // 授权页里的跳转会带相对路径（Location: /v0/resource/...），
            // 默认 WebViewClient 同样会按 file:// 解析。这里统一补成网关绝对地址；
            // 指向外部站点的（https://accounts.google.com 等）原样放行。
            webChromeClient =
                object : WebChromeClient() {
                    /**
                     * TRAE 那一步有概率不是普通导航，而是 window.open 弹新窗口。
                     * 那种情况不会走 shouldOverrideUrlLoading，等于拦不到回调，
                     * 用户最终停在一个「网页无法加载」的空白页上。
                     *
                     * 这里真正接管新窗口：创建一个临时 WebView 并通过 WebViewTransport
                     * 交给系统，让新窗口的内容落在它里面；再用 WebViewClient 把该
                     * 临时 WebView 的每次导航转回主 WebView（主 WebView 有回调拦截）。
                     */
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?,
                    ): Boolean {
                        val parent = view ?: return false
                        val transport = (resultMsg?.obj as? WebView.WebViewTransport) ?: return false
                        val popup =
                            WebView(parent.context).apply {
                                settings.javaScriptEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.domStorageEnabled = true
                                // 与主 WebView 保持同一套 UA，否则同一流程里两段页面
                                // 会被识别成不同设备，跳转行为可能对不上。
                                settings.userAgentString = DESKTOP_UA
                                // 新窗口里的页面同样要能拿到登录态，Cookie 走全局同一份。
                                CookieManager.getInstance().setAcceptCookie(true)
                                webViewClient =
                                    object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(
                                            v: WebView?,
                                            request: WebResourceRequest?,
                                        ): Boolean {
                                            val target = request?.url?.toString() ?: return false
                                            AppLog.i("OAuthSheet", "新窗口导航转交主窗口：$target")
                                            // 主 WebView 的 shouldOverrideUrlLoading 会做回调识别，
                                            // 所以这里只要把地址交给它就够了，不在弹窗里自行处理。
                                            parent.loadUrl(target)
                                            return true
                                        }
                                    }
                                webChromeClient =
                                    object : WebChromeClient() {
                                        override fun onCloseWindow(window: WebView?) {
                                            window?.let { popupWebViews.remove(it) }
                                            runCatching { window?.destroy() }
                                        }
                                    }
                            }
                        // 弹窗登记（OCR #820）：页面不调 window.close 时 onCloseWindow
                        // 永远不来，卡片关闭后弹窗 WebView 连着 Activity 一起泄漏。
                        popupWebViews.add(popup)
                        transport.webView = popup
                        resultMsg?.sendToTarget()
                        AppLog.i("OAuthSheet", "已接管新窗口，导航将转交主 WebView 处理")
                        return true
                    }
                }
            webViewClient =
                object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val next = request?.url?.toString() ?: return false
                        // TRAE 的授权页不是标准 OAuth 重定向：登录完成后会把浏览器
                        // 送到 http://127.0.0.1:<port>/authorize?isRedirect=true
                        //   &authCodeInfo={...}&userInfo={...}，而这个地址没人监听，
                        // 真机上就是「网页无法加载」。授权码其实就在这串 URL 里，
                        // 所以这里截住它，改跳插件自己的 bridge 页把 URL 交回去——
                        // 等同于用户手动「复制地址栏、粘回面板」，只是不用他动手。
                        if (isTraeBounce(next)) {
                            val handled = handoffTraeBounce(v, next)
                            if (handled) return true
                        }
                        val absolute = resolveAuthUrl(next)
                        if (absolute != next) {
                            AppLog.i("OAuthSheet", "相对跳转补全：$next -> $absolute")
                            v?.loadUrl(absolute)
                            return true
                        }
                        return false
                    }
                }
            // 授权页常有移动版样式，但也有一些只适配桌面：按视口宽自排、过宽可横向
            // 滚动，而不是压缩到看不清。
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            // 上游给的可能是相对路径（/v0/resource/plugins/xxx/browser-login?state=...）。
            // WebView 在没有 baseUrl 的情况下会把以 / 开头的路径当成 file 路径，
            // 于是变成 file:///v0/resource/... 并且把查询串里的 ? 编成 %3F，
            // 页面自然打不开（真机上表现为「网页无法加载」）。
            // 这里统一补成网关的绝对地址；已经是 http(s) 的原样用，
            // 不能重复拼前缀。
            val full = resolveAuthUrl(url)
            AppLog.i("OAuthSheet", "授权页加载：$full")
            loadUrl(full)
        }

    /**
     * 判断是不是 TRAE 登录完成后回跳的那个「死地址」。
     *
     * 上游（cpa-workbuddy-plugin 的 traework/browserlogin.go）确认过形状：
     *   http://127.0.0.1:<port>/authorize?isRedirect=true&scope=solo
     *     &authCodeInfo={"AuthCode":...}&loginTraceID=...&userInfo={...}
     * 白名单只要求 loopback 主机 + 路径正好 /authorize，协议和端口随意，
     * 所以这里的判定也只看这两点，加上「确实带了授权码相关参数」，
     * 避免把普通页面误截。
     */
    private fun isTraeBounce(url: String): Boolean {
        if (!OAuthProviders.usesBrowserLoginSubmit(provider.id)) return false
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host != "127.0.0.1" && host != "localhost" && host != "::1") return false
        if (uri.path != "/authorize") return false
        // 只认真正带结果的跳转：有授权码、或明确标了 isRedirect。
        val hasCode = uri.getQueryParameter("authCodeInfo")?.isNotEmpty() == true
        val isRedirect = uri.getQueryParameter("isRedirect") == "true"
        return hasCode || isRedirect
    }

    /**
     * 把 TRAE 的回调 URL 交给插件的 bridge 页完成授权。
     *
     * 不自己解析 authCodeInfo、不自己换 token：bridge 页接受
     * `?state=<state>&url=<整串回调地址>`，由服务端用与面板提交同一套逻辑
     * 解析（extractAuthCode + userInfo）。这样只有一份解析实现，
     * 也不会绕开插件的会话校验——state 仍是 /start 时拿到的那一个。
     *
     * @return true 表示已经接管这次导航，调用方不应再让 WebView 去访问原地址。
     */
    private fun handoffTraeBounce(
        view: WebView?,
        bounced: String,
    ): Boolean {
        val state = session?.state.orEmpty()
        if (state.isEmpty()) {
            AppLog.w("OAuthSheet", "TRAE 回调到达但本地没有 state，无法交回 bridge")
            return false
        }
        val encodedState = android.net.Uri.encode(state)
        val encodedUrl = android.net.Uri.encode(bounced)
        val bridge =
            ProxyHost.baseUrl().trimEnd('/') +
                "/v0/resource/plugins/${provider.pluginId}/browser-login/bridge" +
                "?state=$encodedState&url=$encodedUrl"
        AppLog.i(
            "OAuthSheet",
            "TRAE 回调已截获，改交 bridge 页（state=${state.take(8)}…，回调长度=${bounced.length}）",
        )
        view?.loadUrl(bridge)
        // bridge 页在服务端就把 code 换掉了，正常情况下下一轮轮询就能拿到 Ready。
        // 这里只确保轮询已启动：TRAE 这条链路的入口与别家不同，
        // 不能依赖「返回授权页时会自动开轮询」那个时机。
        startPolling()
        return true
    }

    /**
     * 把授权地址补成 WebView 能直接加载的绝对 URL。
     *
     * 上游（插件的 browser-login 路由）返回的是相对路径，形如
     * `/v0/resource/plugins/traework-provider/browser-login?state=trw-xxx`。
     * 直接丢给 `WebView.loadUrl` 时，因为没有 base URL，以 `/` 开头的字符串
     * 会被当成文件路径解析，最终变成 `file:///v0/resource/...`，
     * 而且 `?` 会被当成路径字符编码成 `%3F`，真机上就报「网页无法加载」。
     *
     * 规则：
     *   · 已经是 http:// 或 https:// 的原样返回，避免重复拼前缀；
     *   · 带 scheme 的（about:/data:/javascript:/blob:/各家自定义 scheme）原样返回，
     *     不能当成网关路径补全——`<网关>/about:blank` 这类地址网关没法服务，
     *     在 shouldOverrideUrlLoading 里还会被强行 loadUrl 回 WebView，把页面搞坏；
     *   · 以 / 开头的补网关地址；
     *   · 其余（像是裸主机名）也按相对路径处理，交由网关转发——
     *     插件的所有路由都挂在网关下。
     */
    private fun resolveAuthUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        if (trimmed.contains(":") && !trimmed.startsWith("/")) return trimmed
        val base = ProxyHost.baseUrl().trimEnd('/')
        val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return base + path
    }

    // ---------------------------------------------------------------- 交互

    /**
     * 更新主按钮。
     *
     * 文案与回调都没变时不重建页面：ComposeCodaSheet 的每次 builder 调用都会提交新
     * 的页面描述，内容区随之重新组合——授权页正在展示时那会把 WebView 整个换掉。
     */
    private fun setPrimary(
        text: String,
        block: (ComposeCodaSheet) -> Unit,
    ) {
        if (primaryText == text && primaryBlock === block) return
        primaryText = text
        primaryBlock = block
        hostSheet.primaryAction(text, block)
    }

    private fun onPrimary(self: ComposeCodaSheet) {
        when (step) {
            0 -> {
                step = 1
                rebuild()
            }

            1 -> {
                if (!authorized) {
                    // 用户点「继续」时还没授权：优先写进进度面板（持久可见），没有面板才退回 Toast。
                    val panel = progress
                    if (panel != null) {
                        panel.append("请先完成授权，再点「继续」", emphasis = true)
                    } else {
                        toast("请先完成授权")
                    }
                    return
                }
                step = 2
                rebuild()
            }

            else -> {
                // 落库完成后再关卡片：先关会触发 teardown 的 interrupt，
                // 补取的模型清单还没回来就被丢弃，账号反而保存不下来。
                commit { self.dismiss() }
            }
        }
    }

    private fun rebuild() {
        // 三步之间（免责 → 授权 → 确认）标题、内容、底部按钮文案都要跟着变，
        // 所以走 navigate 换页而不是只换内容。
        if (step == 1) startAuthorize()
        if (step == 2) startConfirm()
        val text = if (step == 2) "完成" else "继续"
        primaryText = text
        primaryBlock = primaryContinue
        hostSheet.navigate { bindStepPage() }
    }

    /** 进入确认步：向网关要可用模型。 */
    private fun startConfirm() {
        statusText = "读取模型清单…"
        models = emptyList()
        // 轮次令牌：卡片关闭后同一实例再次 show/attachTo 会复用（resetFlow 把 closed 复位、flowGen 前进），
        // 上一轮还在路上的结果只查 closed 会写进新一轮（OCR high），按代际丢弃。
        val gen = flowGen
        spawnWorker {
            // 后台线程异常兜底（OCR high）：不接住的话线程死在 main.post 之前，
            // 界面永远停在「读取模型清单…」，没有任何收口。
            val list =
                runCatching { OAuthLogin.modelsFor(host, provider) }
                    .onFailure { AppLog.e("OAuthSheet", "读取模型清单失败：${it.message}", it) }
                    .getOrDefault(emptyList())
            main.post {
                // 卡片已关闭/拆除或已开始新一轮：迟到的结果不能再写 models（会污染之后的 commit）。
                if (closed || gen != flowGen) return@post
                models = list
                statusText =
                    if (list.isEmpty()) {
                        "网关暂未返回模型，账号已登录，之后可在模型设置里刷新"
                    } else {
                        "可用模型 ${list.size} 个"
                    }
            }
        }
    }

    /** 轮询插件，直到授权成功、失败，或超过插件的会话有效期。 */
    private fun startPolling() {
        if (polling) return
        polling = true
        val startedAt = System.currentTimeMillis()
        // 轮询代际：与 startConfirm 同口径，旧一轮的迟到 poll 结果不能写进新一轮流程（OCR high）。
        val gen = flowGen
        val tick =
            object : Runnable {
                override fun run() {
                    if (closed || !polling || gen != flowGen) return
                    val current =
                        session ?: run {
                            polling = false
                            return
                        }
                    // 插件的登录会话默认 5 分钟过期，过期后 poll 会一直回 wait。
                    // 客户端必须自己收口，否则界面会永远停在"等待授权"。
                    if (System.currentTimeMillis() - startedAt > SESSION_TIMEOUT_MS) {
                        polling = false
                        showAuthNotice("授权超时，请重新发起登录")
                        return
                    }
                    // poll 请求走登记线程：teardown 统一收口（OCR medium/performance）。
                    spawnWorker {
                        // 轮询线程异常兜底（OCR high）：poll 抛出去线程就死在
                        // main.post 之前，polling 卡在 true、超时分支到不了，
                        // 界面永远停在「等待授权」。这里接住并按 Failed 收口，
                        // 让 showAuthNotice 给出终态与重试入口。
                        val result =
                            try {
                                OAuthLogin.poll(host, current)
                            } catch (e: Throwable) {
                                OAuthLogin.Result.Failed("轮询异常：${e.message ?: e.javaClass.simpleName}")
                            }
                        main.post {
                            // 卡片已关闭或已开始新一轮：旧请求的结果直接丢弃。
                            if (closed || !polling || gen != flowGen) return@post
                            when (result) {
                                is OAuthLogin.Result.Ready -> {
                                    polling = false
                                    authorized = true
                                    // 进度面板还在就追加一行，否则给用户明确的 Toast 提示。
                                    val panel = progress
                                    if (panel != null) {
                                        panel.append("授权成功", emphasis = true)
                                    } else {
                                        toast("授权成功")
                                    }
                                    setPrimary("继续", primaryContinue)
                                }

                                is OAuthLogin.Result.Failed -> {
                                    polling = false
                                    showAuthNotice(result.message)
                                }

                                is OAuthLogin.Result.Pending -> {
                                    if (polling) main.postDelayed(this, POLL_INTERVAL_MS)
                                }
                            }
                        }
                    }
                }
            }
        pollTick = tick
        main.postDelayed(tick, POLL_INTERVAL_MS)
    }

    /**
     * 授权步的失败/超时提示（OCR #820）：给重新发起的入口（OCR medium）。
     *
     * 之前这里直接重跑 prepare/begin，插件持续回 Failed 时会无人操作也一路重新建会话。
     * 现在只重建页面（标题/副标题/取消按钮齐全），把发起时机交还给用户——主按钮经
     * [rebuild] 以 step=1 重新渲染授权页，才会真正再跑 prepare/begin。
     */
    private fun showAuthNotice(text: String) {
        // 授权页还在跑的话先停加载：新页面会把它从组合里摘掉（onRelease 负责销毁）。
        webView?.stopLoading()
        webUrl = null
        webTimedOut = false
        // 文本直接写进下面的终态面板（旧面板随即被替换，再向旧面板追加或弹 Toast 都看不见）。
        val idle = ProgressLogState()
        idle.append(text, emphasis = true)
        // 失败/超时是终态：与 startAuthorize 的三个终态分支一样收掉进度条。
        idle.finish()
        progress = idle
        phase = AuthorizePhase.IDLE
        primaryText = "重新发起登录"
        primaryBlock = primaryRestartLogin
        hostSheet.navigate { bindStepPage() }
    }

    /**
     * 收尾：把账号落成一条普通 provider（baseUrl 指向本机网关）。
     *
     * [onDone] 在落库结束后于主线程调用，用来关卡片。关闭必须排在落库之后：
     * 关卡片会触发 teardown 去 interrupt 后台线程，若补取模型清单还在路上，
     * 迟到的结果会被 closed 守卫丢掉，用户点了「完成」账号却一条没保存。
     */
    private fun commit(onDone: () -> Unit) {
        // 补取期间重复点「完成」只算一次，避免重复落库与重复关闭。
        if (committing) return
        committing = true
        // 用户可能在「读取模型清单…」还没回来时就点了完成；这时 models 是空的，
        // 落库会存下一条没有模型的供应商，面板要等下次启动对账才恢复。
        // 空清单就再取一次，取不到才按空保存（启动对账还会补）。
        // 线程里的 modelsFor 有 HTTP 异常兜底（OCR high）：抛出去会让
        // finishCommit 不跑，用户明明授权成功了却既不落库也不报失败。
        if (models.isEmpty()) {
            // 与 startConfirm 同口径：补取期间卡片可能关了又重新 show（closed 复位），
            // 按代际丢弃上一轮的结果，避免把旧清单写进新流程（OCR high）。
            val gen = flowGen
            spawnWorker {
                val live =
                    runCatching { OAuthLogin.modelsFor(host, provider) }
                        .onFailure { AppLog.e("OAuthSheet", "确认阶段取模型清单失败：${it.message}", it) }
                        .getOrDefault(emptyList())
                // 用户在补取期间自己关了卡片：按取消处理，不再落库，也不再回调关闭。
                main.post {
                    if (closed || gen != flowGen) {
                        // 同一代内被关闭才复位 committing；换代时 resetFlow 已复位过，
                        // 这里不能碰新一轮的 committing（可能正被新一轮的「完成」占用）。
                        if (gen == flowGen) committing = false
                        return@post
                    }
                    finishCommit(live)
                    committing = false
                    onDone()
                }
            }
        } else {
            finishCommit(models)
            committing = false
            onDone()
        }
    }

    private fun finishCommit(list: List<String>) {
        val saved = OAuthLogin.save(host, provider, list)
        // 供应商落库后作废设置页快照，否则模型设置里看不到刚加的这条（#615）。
        SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
        if (!saved) {
            // 落库被拒（配置损坏保护）时不能提示「已添加」：重启后这条供应商会消失，
            // 用户会以为加成功了。如实报失败，且不触发后续重启/刷新。
            Toast.makeText(host, "${provider.name} 保存失败，请检查配置后重试", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(host, "${provider.name} 已添加", Toast.LENGTH_SHORT).show()
        // 列表那层要重新拉一次账号，否则新号不会出现。
        onAdded?.invoke()
        // 内核只在启动时读一次 provider_config.json。不重启它，新供应商与它的模型
        // 就不会进 settings.model.available —— 界面表现是「核心运行中，但模型列表里
        // 没有刚授权的那家」，而且重启应用后才突然出现，极难复现。
        //
        // 冷启动或正在解包时不能直接 restartCore：那会与首次 ensureStarted 抢时序，
        // 重启请求可能先到、首次启动后到，结果又回到旧配置。ensureStarted 会在这里
        // 排队，等当前启动结束后再重启。内核根本没起过则无需重启，它下次启动自然读新文件。
        val controller = ZController.get(host)
        if (!controller.runtime.isRunning && !controller.runtime.isStarting) return
        controller.ensureStarted { _, _ ->
            controller.restartCore { ok, msg ->
                if (!ok) AppLog.w("OAuthSheet", "授权后重启内核失败：$msg")
            }
        }
    }

    private fun teardown() {
        closed = true
        polling = false
        // 收掉还在跑的后台线程（OCR medium/performance）：prepare/begin/poll/
        // modelsFor 都是裸 daemon 线程，只翻 closed 标志拦不住它们的网络请求
        // 与网关登录会话，线程还握着 host 回调。interrupt 对阻塞在 socket 读上
        // 的同步请求只是尽力而为；真正的收口是上面的 closed 检查把迟到的
        // main.post 全部丢弃，已结束的线程出列后不再持有引用。
        for (thread in workers) thread.interrupt()
        workers.clear()
        pollTick?.let { main.removeCallbacks(it) }
        pollTick = null
        cookieFallback?.let { main.removeCallbacks(it) }
        cookieFallback = null
        session = null
        progress = null
        // 授权页 WebView 的销毁交给 AndroidView 的 onRelease：浮层移除后它才脱离
        // 视图系统，destroy 的契约要求如此。这里只停加载。
        webView?.stopLoading()
        webView = null
        webUrl = null
        // 弹窗与主 WebView 同生命周期（OCR #820）。
        for (popup in popupWebViews) {
            runCatching {
                popup.stopLoading()
                popup.destroy()
            }
        }
        popupWebViews.clear()
    }

    // ---------------------------------------------------------------- 小部件

    /** 平台选择行与站点选择行的点击监听（两处共用）。 */
    private fun realmListener(onPick: () -> Unit): SettingsActionListener =
        object : SettingsActionListener {
            override fun onRadioSelect(key: String) = Unit

            override fun onToggleChange(
                key: String,
                checked: Boolean,
            ) = Unit

            override fun onValueClick(key: String) {
                if (key == "pick_realm") onPick()
            }
        }

    /**
     * 打开站点选择页：国内版 / 国际版二选一，在同一张卡片里换页（#1097）。
     *
     * 原来另开一张选择卡，选完关掉再回免责声明页：卡片先收下去再撑回来，看着像重建。
     * 点遮罩 / 按返回不该把整条登录流程收掉，用 onCloseRequest 退回主流程那一页。
     */
    private fun openRealmPicker() {
        hostSheet.navigate {
            title("登录站点")
            secondaryAction("返回") { it.navigate { bindStepPage() } }
            onCloseRequest { hostSheet.navigate { bindStepPage() } }
            content { RealmPickerContent() }
        }
    }

    /** 站点选择页的内容（#1097）。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun RealmPickerContent() {
        SettingsList(
            rows =
                listOf(
                    SettingRow.Value(REALM_CN, if (realm == "cn") "当前" else "", "realm_cn"),
                    SettingRow.Value(REALM_GLOBAL, if (realm == "global") "当前" else "", "realm_global"),
                ),
            modifier = Modifier.fillMaxWidth(),
            listener =
                object : SettingsActionListener {
                    override fun onRadioSelect(key: String) = Unit

                    override fun onToggleChange(
                        key: String,
                        checked: Boolean,
                    ) = Unit

                    override fun onValueClick(key: String) {
                        realm = if (key == "realm_global") "global" else "cn"
                        // 选完站点就回主流程那一页，同一张卡片换页（#1097）。
                        hostSheet.navigate { bindStepPage() }
                    }
                },
            horizontalInset = 0.dp,
        )
    }

    /** 起一个登记在案的 daemon 后台线程；跑完（含被中断）后自行出列。 */
    private fun spawnWorker(block: () -> Unit) {
        val thread =
            Thread {
                try {
                    block()
                } catch (_: InterruptedException) {
                    // teardown 触发的中断：请求按取消处理，不再回调。
                } finally {
                    // currentThread() 必须在工作线程上取：main.post 的 lambda 跑在
                    // 主线程，那里取到的永远是主线程，出列等于空操作。
                    val self = Thread.currentThread()
                    main.post { workers.remove(self) }
                }
            }
        workers.add(thread)
        thread.isDaemon = true
        thread.start()
    }

    private fun toast(text: String) {
        Toast.makeText(host, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val POLL_INTERVAL_MS = 2_000L

        /** 插件侧登录会话 5 分钟过期，客户端按同一上限收口。 */
        const val SESSION_TIMEOUT_MS = 5 * 60_000L

        /** 站点选择里两个选项的展示名。 */
        const val REALM_CN = "国内版（copilot.tencent.com）"
        const val REALM_GLOBAL = "国际版（workbuddy.ai）"

        /**
         * 授权页 WebView 统一使用的桌面端 UA。
         *
         * 这些 OAuth 授权页都是为桌面浏览器设计的；TRAE 的授权链接里甚至
         * 写死了 x_device_type=windows、x_app_type=stable（照抄 Electron 客户端）。
         * WebView 默认发移动端 UA，页面会按移动端渲染，与服务端认定的设备类型
         * 对不上，登录控件与跳转行为都可能跟着变。
         */
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
