package com.coda.mobileui.core

import android.content.Context
import androidx.annotation.WorkerThread
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * OAuth 授权登录。
 *
 * 本质很简单：OAuth 供应商就是一条普通 provider，`baseUrl` 指向本机网关，`apiKey` 用网关
 * 发给下游的密钥。真正拿到账号凭据这一步交给 CLIProxyAPI 宿主与它的插件——它们跑在本机
 * 子进程里，所以用户不需要自己再部署服务端。内核完全不用改，它看到的只是一条普通配置。
 *
 * 这里只做四件事：确保宿主与插件就位、开始登录、查登录结果、把结果落成一条 provider。
 * 不解析各家登录协议细节，那些都在插件里。
 */
object OAuthLogin {
    private const val TAG = "OAuthLogin"

    /** 一次登录的中间状态。插件按 [providerId] 区分，[state] 由插件发给我们。 */
    data class Session(
        val providerId: String,
        /**
         * 宿主插件标识。
         *
         * 管理面路由是按它命名的（`/plugins/<pluginId>/...`），而 [providerId] 是平台 id，
         * 两者不一定相同（traework 与 traework-provider）。轮询若拿平台 id 拼路径，
         * 请求会 404，界面就停在「等待授权」。
         */
        val pluginId: String,
        val state: String,
        /** 需要用户打开或扫码的地址。 */
        val authUrl: String,
        /** 设备码流程的短码，其它流程为空。 */
        val userCode: String,
    )

    /** 登录结果。 */
    sealed class Result {
        data object Pending : Result()

        data object Ready : Result()

        data class Failed(
            val message: String,
        ) : Result()
    }

    /**
     * 最近一次 begin() 失败的具体原因。
     *
     * 之前失败只返回 null，界面只能显示一句「请重试」，但真实情况可能是
     * 面板没应答、返回非 JSON、或者字段名对不上——三种的修法完全不同。
     * 这里把原始响应片段也带出来，排查时不用再猜。
     *
     * begin() 跑在后台线程（它要发 HTTP），界面在主线程读这个字段，
     * 所以必须 @Volatile，否则可能读到旧值、把上一次的原因当成这一次的。
     */
    @Volatile
    var lastBeginError: String? = null
        private set

    /**
     * 准备宿主：装配 Linux 环境、备好宿主二进制与该供应商的插件，然后启动并等到能应答健康检查。
     *
     * 全部幂等，重复调用只是快速返回。整个过程要放在后台线程。
     *
     * 顺序必须是这样，不能颠倒：二进制与插件都落在 rootfs 内，而 rootfs 由环境装配产生；
     * 插件又必须在宿主进程拉起**之前**放到位，宿主启动时才会扫描到它。所以是
     * 环境 → 二进制 → 插件 → 启动，一次起步，不需要为加载插件再重起一遍。
     */
    @WorkerThread
    fun prepare(
        ctx: Context,
        provider: OAuthProviders.Provider,
        onProgress: (String) -> Unit = {},
    ): Boolean = afterRecovery(ctx) { prepareGateway(ctx, provider, onProgress) } ?: false

    private fun prepareGateway(
        ctx: Context,
        provider: OAuthProviders.Provider,
        onProgress: (String) -> Unit,
    ): Boolean {
        // CodeBuddy 走独立网关：静态二进制，不需要 glibc 包装与插件目录。
        if (OAuthProviders.usesWorkBuddyGateway(provider.id)) {
            if (!LinuxEnv(ctx).isReady()) {
                onProgress("装配 Linux 环境…")
                if (!LinuxEnv(ctx).ensureReady(onProgress)) {
                    onProgress("Linux 环境装配失败，网关无法启动")
                    return false
                }
            }
            val ok = WorkBuddyGateway.start(ctx, onProgress)
            if (!ok) WorkBuddyGateway.lastError?.let(onProgress)
            return ok
        }
        // 把环境与二进制备好（含 rootfs 装配与资产释放），这一步不改动进程状态。
        if (!ProxyHost.ensureRuntime(ctx, onProgress)) {
            ProxyHost.lastError?.let(onProgress)
            return false
        }
        if (!ProxyHost.ensurePlugin(ctx, provider, onProgress)) {
            ProxyHost.lastError?.let(onProgress)
            return false
        }
        val ok = ProxyHost.start(ctx, onProgress)
        if (!ok) ProxyHost.lastError?.let(onProgress)
        return ok
    }

    /**
     * 开始一次登录。
     *
     * 走宿主按插件挂的 `/<pluginId>-auth-url`：宿主替插件调 `auth.login.start`，
     * 回 `{state, url, status}`。插件为每次登录建立独立 cookie jar，连续登录多批账号不会互串。
     * 设备码流程还会带 `user_code`，其余字段名各家略有差异，一并兜住。
     *
     * [realm] 只对 CodeBuddy 有意义：`global` 走 workbuddy.ai，其余（含空）走
     * copilot.tencent.com。它是**账号级**属性而不是供应商级——同一个网关里可以
     * 同时挂国内号和国际号，所以每次登录都要单独指定，不能按 provider.id 定死。
     */
    fun begin(
        ctx: Context,
        provider: OAuthProviders.Provider,
        realm: String = "cn",
    ): Session? {
        // 每次发起前清空，避免失败时显示上一次的陈旧原因。
        lastBeginError = null
        // CodeBuddy：走 workbuddy2api 内嵌面板的设备授权端点。
        if (OAuthProviders.usesWorkBuddyGateway(provider.id)) {
            // 只认 global，其余一律回落到 cn：上游的 loginEndpoints 就是这么兜底的。
            val effectiveRealm = if (realm == "global") "global" else "cn"
            val raw =
                panelJson(
                    "/panel/api/login/start",
                    method = "POST",
                    payload =
                        org.json
                            .JSONObject()
                            .put("realm", effectiveRealm)
                            .toString(),
                    // 只有 begin 这条链路才写 lastBeginError：它是给界面看的 begin 诊断。
                    onError = { lastBeginError = it },
                ) ?: run {
                    // panelJson 失败时已经把具体原因（HTTP 状态码或异常类型）写进
                    // lastBeginError。这里只有在它没写时才兜底，否则会把真实原因
                    // 覆盖成一句「无响应」，诊断信息等于白埋。
                    if (lastBeginError == null) {
                        lastBeginError = "面板 /panel/api/login/start 无响应（网关在家但接口不通）"
                    }
                    return null
                }
            val body =
                runCatching { org.json.JSONObject(raw) }.getOrNull() ?: run {
                    lastBeginError = "面板返回非 JSON：${raw.take(200)}"
                    return null
                }
            val state = body.optStringOrEmpty("state")
            // 上游实际字段名是 url（不是 authUrl）：loginStart 里
            // writeJSON(..., {"ok":true,"url":st.AuthURL,"state":st.State,"realm":realm})。
            // 这里两种都收，优先 url——只认 authUrl 会永远拿不到地址，表现为
            // 「网关启动成功但无法发起授权」，而日志里看不出任何异常。
            val url = body.optStringOrEmpty("url").ifEmpty { body.optStringOrEmpty("authUrl") }
            if (state.isEmpty() || url.isEmpty()) {
                lastBeginError = "面板响应缺少字段：${raw.take(300)}"
                return null
            }
            return Session(provider.id, provider.pluginId, state, url, "")
        }
        // TRAE SOLO 的登录链路与其余家不同，不能用通用的 `<pluginId>-auth-url`。
        //
        // 上游（luode0320/cpa-workbuddy-plugin 的 traework/browserlogin.go）说明：
        // 它的授权页不是标准 OAuth 重定向，登录后浏览器会被带到
        //   http://127.0.0.1:<port>/authorize?isRedirect=true&authCodeInfo={...}&...
        // 授权码藏在 authCodeInfo 这个 JSON 查询参数里，不回传 ?code=&state=。
        // 而且这个回调地址**没人监听**，上游的设计是让用户把地址栏里那串 URL
        // 复制出来，粘回面板的「粘贴回调地址」框，由面板 POST /browser-login/submit
        // 完成换 token。
        //
        // 在 App 内嵌 WebView 里用户看不到地址栏，这一步没法手动完成，
        // 所以这里必须走它自己的两个接口：/browser-login/start 拿授权地址，
        // 再由 WebView 拦截跳转、把回调 URL 交给 /browser-login/submit。
        if (OAuthProviders.usesBrowserLoginSubmit(provider.id)) {
            val path = "/v0/management/plugins/${provider.pluginId}/browser-login/start"
            // redirect_origin 只允许 origin（不能带路径/query），插件会用它拼出
            // http://127.0.0.1:<port>/authorize 这个必须精确匹配白名单的形状。
            // 直接给网关地址即可：端口与网关一致，正好被 WebView 拦截。
            val payload =
                org.json
                    .JSONObject()
                    .put("redirect_origin", ProxyHost.baseUrl())
                    .toString()
            val body =
                ProxyHost.managementJson(ctx, path, method = "POST", body = payload) ?: run {
                    val detail = ProxyHost.lastError
                    lastBeginError =
                        if (detail.isNullOrEmpty()) {
                            "宿主管理面 $path 无响应（TRAE 插件可能未就绪）"
                        } else {
                            "宿主管理面 $path 失败：$detail"
                        }
                    return null
                }
            val data = body.optJSONObject("data") ?: body
            val state = data.optStringOrEmpty("state")
            val url = data.optStringOrEmpty("auth_url").ifEmpty { data.optStringOrEmpty("url") }
            // state 与 url 都必须有：poll() 用 state 去读 /browser-login/result，
            // 缺 state 的会话永远拿不到结果，界面会一直停在「等待授权」。
            if (state.isEmpty() || url.isEmpty()) {
                // 插件失败时会回 {"error": "..."}，原样带出来，别吞掉。
                val err = data.optStringOrEmpty("error").ifEmpty { body.optStringOrEmpty("error") }
                lastBeginError =
                    when {
                        err.isNotEmpty() -> "TRAE 授权地址获取失败：$err"
                        url.isEmpty() -> "TRAE 授权响应缺少 auth_url：${body.toString().take(300)}"
                        else -> "TRAE 授权响应缺少 state：${body.toString().take(300)}"
                    }
                return null
            }
            AppLog.i(TAG, "TRAE 浏览器授权已发起 state=${state.take(8)}…")
            // 轮询读的是插件自己的结果接口，路径按 pluginId 拼：平台 id 是 traework，
            // 插件标识是 traework-provider，用前者会 404。
            return Session(provider.id, provider.pluginId, state, url, "")
        }
        val authUrlPath = "/v0/management/${provider.pluginId}-auth-url"
        val body =
            ProxyHost.managementJson(
                ctx,
                authUrlPath,
                method = "GET",
            ) ?: run {
                // 宿主的管理面是把请求转发给插件处理的（pluginabi 里是
                // management.register / management.handle 两个方法），没有固定的
                // 路径表。所以这里拿不到时，必须把「请求了哪条路径」和
                // 「ProxyHost 记下的原因」一起带出来——只显示一句「请重试」，
                // 排查时无从下手。
                val detail = ProxyHost.lastError
                lastBeginError =
                    if (detail.isNullOrEmpty()) {
                        "宿主管理面 $authUrlPath 无响应（宿主可能未就绪或该插件未注册该路由）"
                    } else {
                        "宿主管理面 $authUrlPath 失败：$detail"
                    }
                return null
            }
        // 宿主的这层响应是扁平的，没有 data 包装，但兼容一层以防上游改形。
        val data = body.optJSONObject("data") ?: body
        val state = data.optStringOrEmpty("state").ifEmpty { data.optStringOrEmpty("flow_id") }
        val url =
            data
                .optStringOrEmpty("url")
                .ifEmpty { data.optStringOrEmpty("auth_url") }
                .ifEmpty { data.optStringOrEmpty("authUrl") }
                .ifEmpty { data.optStringOrEmpty("authorize_url") }
                .ifEmpty { data.optStringOrEmpty("verification_uri_complete") }
                .ifEmpty { data.optStringOrEmpty("verification_uri") }
        val code = data.optStringOrEmpty("user_code")
        // state 与 url 都必须有：poll() 所有分支都把 session.state 拼进请求
        // （get-auth-status?state=、browser-login/result 的 state 字段），
        // 空 state 的会话永远拿不到结果，界面会一直停在「等待授权」。
        if (state.isEmpty() || url.isEmpty()) {
            // 同样不能静默返回：拿到响应但字段都不认识，说明插件返回的形状
            // 与预期不同，必须把原文片段带出来才定位得了。
            lastBeginError = "宿主管理面响应缺少 state/url 字段：${body.toString().take(300)}"
            return null
        }
        return Session(provider.id, provider.pluginId, state, url, code)
    }

    /**
     * 查一次登录结果。调用方自己按秒轮询。
     *
     * 宿主的会话状态只有三种取值：`wait` 等待、`ok` 完成、`error` 失败。
     * 没有单独的"已就绪"状态——`ok` 即表示凭据已经落盘。
     */
    fun poll(
        ctx: Context,
        session: Session,
    ): Result {
        // CodeBuddy：workbuddy2api 用 done 布尔表示完成，错误通过 message 给。
        if (OAuthProviders.usesWorkBuddyGateway(session.providerId)) {
            // 面板失败时把原因（HTTP 状态码或异常类型）记到局部变量：这里只用来区分
            // 传输抖动与终态失败，不能写 lastBeginError（那是 begin 的诊断）。
            var panelErr: String? = null
            val raw =
                panelJson(
                    "/panel/api/login/poll?state=${android.net.Uri.encode(session.state)}",
                    method = "GET",
                    onError = { panelErr = it },
                ) ?: return pollTransportFailure(panelErr)
            val body =
                runCatching { org.json.JSONObject(raw) }.getOrNull()
                    ?: return Result.Failed("网关返回无法解析")
            // 先判 error：失败响应也可能带 done=true，先判 done 会把失败当成功落库。
            // 显式 JSON null 时 optString 返回字面 "null"（OCR #820），先判 isNull。
            val err = body.optStringOrEmpty("error")
            if (err.isNotEmpty()) return Result.Failed(err)
            if (body.optBoolean("done", false)) {
                // 失败原因也可能只走 message（workbuddy2api 的失败响应就带 message）。
                // done=true 时只判 error 会把一次失败的登录当成成功落库，写进一条
                // 永远 401 的 provider。
                val msg = body.optStringOrEmpty("message")
                if (msg.isNotEmpty()) return Result.Failed(msg)
                return Result.Ready
            }
            // 设备流通常要用户在浏览器里点确认，未完成时正常返回 pending。
            return Result.Pending
        }
        // TRAE：它有自己的一套会话与结果接口，get-auth-status 对它无效。
        // bridge 页结算后把结果写进 state 会话，这里读 /browser-login/result
        // （read-once：读走即删）。
        if (OAuthProviders.usesBrowserLoginSubmit(session.providerId)) {
            val path = "/v0/management/plugins/${session.pluginId}/browser-login/result"
            val payload =
                org.json
                    .JSONObject()
                    .put("state", session.state)
                    .toString()
            val raw =
                ProxyHost.managementJson(ctx, path, method = "POST", body = payload)
                    ?: return pollTransportFailure(ProxyHost.lastError)
            val data = raw.optJSONObject("data") ?: raw
            // 未完成的会话返回 pending=true，这是正常状态，不是失败。
            if (data.optBoolean("pending", false)) return Result.Pending
            if (data.optBoolean("ok", false)) return Result.Ready
            // 走到这里说明会话已结算但结果是失败。
            //
            // 注意 result 是 read-once：读一次就把会话删了，所以这里必须一次判死，
            // 不能再返回 Pending 去等下一轮——那样第二轮只会拿到
            // 「授权结果不存在或已被读取」，真正的原因反而丢了。
            val err = data.optStringOrEmpty("error")
            return Result.Failed(
                if (err.isNotEmpty()) err else "TRAE 授权未完成：${raw.toString().take(200)}",
            )
        }
        val body =
            ProxyHost.managementJson(
                ctx,
                "/v0/management/get-auth-status?state=${android.net.Uri.encode(session.state)}",
                method = "GET",
            ) ?: return pollTransportFailure(ProxyHost.lastError)
        val data = body.optJSONObject("data") ?: body
        return when (data.optStringOrEmpty("status")) {
            "ok", "ready", "success" -> Result.Ready
            "error", "failed" -> Result.Failed(data.optStringOrEmpty("error").ifEmpty { "授权失败" })
            else -> Result.Pending
        }
    }

    /**
     * 轮询拿不到可用响应时区分两类失败（OCR R1 medium）：
     *
     *  - 传输层失败（连不上 / 超时）：请求没到宿主、会话还没结算，返回 [Result.Pending]
     *    让调用方下一轮再读。一次网络抖动就把本来有效的登录判死，代价太大；
     *    TRAE 的 result 还是 read-once，误判更没得救。
     *  - 宿主明确回了错误状态（HTTP 4xx/5xx）或其他异常：按原来的终态失败处理。
     *
     * 判定依据是 ProxyHost / panelJson 写进诊断的前缀（"…请求失败" 对 "…HTTP"）。
     * 格式对不上时退回 Failed，和原来的行为一致，不会把轮询卡死。
     */
    private fun pollTransportFailure(detail: String?): Result {
        if (detail != null && detail.contains("请求失败")) {
            AppLog.w(TAG, "轮询暂时失败，按传输错误继续等待：$detail")
            return Result.Pending
        }
        return Result.Failed(detail?.takeIf { it.isNotEmpty() }?.let { "无法连接网关：$it" } ?: "无法连接网关")
    }

    /**
     * 把登录成功的供应商落成一条普通 provider 配置。
     *
     * 这是整个方案的关键简化：内核只认 `provider_config.json` 里的一条规则，`baseUrl` 指向
     * 本机网关，走的还是它原有的 OpenAI 兼容通路，没有任何 OAuth 特例。
     */
    fun save(
        ctx: Context,
        provider: OAuthProviders.Provider,
        models: List<String>,
    ): Boolean {
        val wb = OAuthProviders.usesWorkBuddyGateway(provider.id)
        // 去空、去重：网关偶尔把同一模型注册两次（多账号各注册一份），
        // 重复项会让内核的模型下拉出现两行一样的名字。
        val clean = models.filter { it.isNotBlank() }.distinct()
        // 读改写必须在同一把锁内：两次并发授权各自 load 再 save，
        // 后写的那次会把前一次整条覆盖，刚授权完的账号凭空消失。
        //
        // update 会返回 false（配置损坏保护时拒绝落盘）：以前丢弃返回值、save 又是 Unit，
        // 写盘被拒时界面照样提示「授权成功」，供应商却没进 provider_config.json，
        // 重启后账号凭空消失。这里把结果原样返回，由调用方决定怎么提示。
        val saved =
            ProviderStore.update(ctx) { list ->
                ProviderStore.upsert(
                    list,
                    ProviderStore.Provider(
                        id = provider.id,
                        name = provider.name,
                        apiType = "openai-chat-completions",
                        // 指向本机网关，内核照旧走它原有的 OpenAI 兼容通路。
                        baseUrl = if (wb) WorkBuddyGateway.baseUrl() + "/v1" else ProxyHost.baseUrl() + "/v1",
                        // 网关对下游的密钥；宿主用同一个管理密钥即可，本机回环不外露。
                        // 密钥按安装随机生成，取值前确保已就位（#19）。
                        apiKey =
                            if (wb) {
                                WorkBuddyGateway.apiKey()
                            } else {
                                ProxyHost.initKeys(ctx)
                                ProxyHost.clientKey()
                            },
                        models = clean.toMutableList(),
                        // 关键：标成 OAuth 来源。列表页据此把它认作「OAuth 添加的供应商」，
                        // 点进去直接回到对应平台的管理页，而不是甩一堆手填字段给它看。
                        // 不标记的话，落库后就是一条普通 api-key 供应商，用户会觉得「我明明是授权登录的」。
                        kind = ProviderStore.ProviderKind.LLM,
                        origin = ProviderStore.ProviderOrigin.OAUTH,
                    ),
                )
            }
        if (!saved) {
            AppLog.w(TAG, "${provider.id} 落库失败（配置损坏保护拒绝了写盘），重启后该供应商会消失")
        }
        return saved
    }

    /**
     * 取字符串字段，显式 JSON `null` 归一成空串。
     *
     * Android 的 `optString` 对显式 JSON `null` 返回字面量 `"null"`（非空），
     * 会让后面的 `ifEmpty { … }` 把它当成有效值，结果是 `Session(authUrl = "null")`
     * 或把 `"null"` 当错误信息抛给用户（OCR #820）。先判 `isNull` 再取。
     */
    private fun JSONObject.optStringOrEmpty(key: String): String = if (isNull(key)) "" else optString(key)

    /** 从 `/v1/models` 的两种形状里读出模型 id 列表。 */
    private fun readModelIds(body: JSONObject): List<String> {
        val array = body.optJSONArray("data") ?: body.optJSONArray("models") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            when (val item = array.opt(i)) {
                is String -> out += item
                is JSONObject -> item.optStringOrEmpty("id").takeIf { it.isNotEmpty() }?.let { out += it }
            }
        }
        return out
    }

    /**
     * 取**指定供应商**在它自己那台网关上的模型。
     *
     * 不能用 [models]：那个函数只看哪个网关在跑，两个网关同时活着时
     * 永远优先 CodeBuddy。授权 Cursor 却把 CodeBuddy 的模型写进 Cursor 的
     * provider 配置，内核按 providerId/modelId 注册时一条都对不上，
     * 表现就是「供应商在、模型列表空」。
     */
    fun modelsFor(
        ctx: Context,
        provider: OAuthProviders.Provider,
    ): List<String> {
        val raw =
            if (OAuthProviders.usesWorkBuddyGateway(provider.id)) {
                if (!WorkBuddyGateway.isRunning) return emptyList()
                panelJsonObject("/v1/models", "GET")?.let { readModelIds(it) }.orEmpty()
            } else {
                if (!ProxyHost.isRunning) return emptyList()
                ProxyHost.clientJson(ctx, "/v1/models")?.let { readModelIds(it) }.orEmpty()
            }
        // 插件按自家前缀注册模型；网关里同时挂着别家账号时不能全收。
        // 归属按最长前缀判定：`trae-` 是 `traework-` 的前缀，只判 startsWith 会互相吞并。
        val prefixes = OAuthProviders.all.map { it.id to OAuthProviders.modelPrefix(it) }
        return filterModelsForProvider(raw, provider.id, prefixes)
    }

    internal fun filterModelsForProvider(
        raw: List<String>,
        providerId: String,
        prefixes: List<Pair<String, String>>,
    ): List<String> {
        val mine = raw.filter { OAuthProviders.ownerOf(it, prefixes) == providerId }
        if (mine.isNotEmpty()) return mine
        // 有些插件本来就不带前缀。但要先确认网关里这批名字不是别家的：
        // 只要有一条命中某家的前缀，就宁可返回空，也不要把别家模型写进这条配置。
        val looksForeign = raw.any { OAuthProviders.ownerOf(it, prefixes) != null }
        return if (looksForeign) emptyList() else raw
    }

    // ---------- WorkBuddy 网关的 HTTP 调用 ----------

    /**
     * 向 [WorkBuddyGateway] 发一次请求，返回原始响应体。
     *
     * 与 ProxyHost 一样显式绕过系统代理：设备上装有代理软件时，默认 ProxySelector
     * 会把 127.0.0.1 也交给代理，表现为「网关明明在跑却连不上」。
     */
    private fun panelJson(
        path: String,
        method: String,
        payload: String? = null,
        onError: ((String) -> Unit)? = null,
    ): String? {
        val url = WorkBuddyGateway.baseUrl() + path
        AppLog.i("OAuthLogin", "面板请求 $method $url（网关运行中=${WorkBuddyGateway.isRunning}）")
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn =
                (
                    java.net
                        .URL(url)
                        .openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
                ).apply {
                    requestMethod = method
                    connectTimeout = 10_000
                    // login/start 要拿上游的 state，慢起来能到十几秒；给 30 秒避免
                    // 把「上游慢」误报成「面板不通」。
                    readTimeout = 30_000
                    setRequestProperty("Authorization", "Bearer ${WorkBuddyGateway.apiKey()}")
                    if (payload != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
            if (payload != null) {
                conn.outputStream.use { it.write(payload.toByteArray()) }
            }
            val code = conn.responseCode
            val ok = code in 200..299
            val text =
                (if (ok) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
            if (ok) {
                text
            } else {
                // 把状态码与响应体带出去：面板的错误是 {ok:false,error:"..."}，
                // 只记「失败了」等于什么都没记。
                AppLog.w("OAuthLogin", "$path → HTTP $code：${text?.take(300)}")
                // 诊断归属调用方：这里被 begin/poll/modelsFor 共用，无条件写 lastBeginError
                // 会让轮询或取模型的失败覆盖界面上 begin 的原因（#313）。
                onError?.invoke("面板 HTTP $code（$url）：${text?.take(200).orEmpty()}")
                null
            }
        } catch (e: Exception) {
            // 只收 Exception：Throwable 会把 OutOfMemoryError 一类致命错误也吞成
            // 「面板请求失败」，真实故障就再也看不到了（#314）。
            // 区分「连不上」与「连上了但没回」：前者是进程/端口问题，
            // 后者是上游卡住。两者的排查方向完全相反，不能混成一句话。
            val kind =
                when (e) {
                    is java.net.ConnectException -> "无法连接（网关未监听该端口）"
                    is java.net.SocketTimeoutException -> "读取超时（面板已连接但 30 秒无响应，多半卡在等上游）"
                    else -> "${e.javaClass.simpleName}: ${e.message}"
                }
            AppLog.w("OAuthLogin", "$path 请求失败：$kind url=$url")
            onError?.invoke("面板请求失败：$kind（$url）")
            null
        } finally {
            // disconnect 必须在 finally：写 body / 读 responseCode / 读流任一抛异常时
            // 都会跳过原来写在正常路径上的 disconnect，反复失败会耗尽连接池（#314）。
            runCatching { conn?.disconnect() }
        }
    }

    private fun panelJsonObject(
        path: String,
        method: String,
    ): JSONObject? = panelJson(path, method)?.let { runCatching { JSONObject(it) }.getOrNull() }

    internal data class GatewayStatus(
        val endpointChanged: Boolean,
        val gatewayDown: Boolean,
    )

    // 手动授权和冷启动都会装配 rootfs、拉起写入进程。恢复失败时不开网关，也不读写供应商。
    private fun <T : Any> afterRecovery(
        ctx: Context,
        block: () -> T,
    ): T? {
        var result: T? = null
        BackupRollback.withRecoveredSettings(ctx) { result = block() }
        return result
    }

    /** 从首次读取到端点、模型回写及就绪检查都持同一把备份锁，不能在中间停机做快照。 */
    @WorkerThread
    internal fun reconcileStoredGateways(ctx: Context): GatewayStatus? =
        afterRecovery(ctx) {
            val changed = ensureStoredGateways(ctx)
            refreshStoredModels(ctx)
            val down =
                runCatching {
                    ProviderStore.load(ctx).any {
                        if (it.origin != ProviderStore.ProviderOrigin.OAUTH) return@any false
                        if (OAuthProviders.usesWorkBuddyGateway(it.id)) !WorkBuddyGateway.isRunning else !ProxyHost.isRunning
                    }
                }.getOrDefault(false)
            GatewayStatus(changed, down)
        }

    /**
     * 启动时把已保存的 OAuth 供应商接回可用的网关。
     *
     * 两个必须做的事：
     *  1. 如果配置里有 OAuth 供应商，就把对应网关拉起来——否则重启 App 后凭据在、
     *     网关不在，请求全部连不上。
     *  2. 网关端口可能因为占用而从默认值漂移（8317 → 18317…），供应商里存的是
     *     授权当时的端口。这里把 baseUrl/apiKey 改写成当前真实值，返回是否有改动，
     *     调用方据此重启内核让新配置生效。
     */
    private fun ensureStoredGateways(ctx: Context): Boolean {
        val list = ProviderStore.load(ctx)
        val oauth = list.filter { it.origin == ProviderStore.ProviderOrigin.OAUTH && OAuthProviders.byId(it.id) != null }
        if (oauth.isEmpty()) return false
        val needWb = oauth.any { OAuthProviders.usesWorkBuddyGateway(it.id) }
        val needProxy = oauth.any { !OAuthProviders.usesWorkBuddyGateway(it.id) }

        // 启动失败必须留痕：静默 continue 会让「凭据在、网关不在、端口是旧的」变成
        // 一个没有任何日志的黑洞，用户只看到请求全失败（#315）。
        if (needWb && !WorkBuddyGateway.isRunning) {
            AppLog.i(TAG, "启动时拉起 WorkBuddy 网关")
            if (!WorkBuddyGateway.start(ctx, { AppLog.i(TAG, "WorkBuddy：$it") })) {
                AppLog.w(TAG, "WorkBuddy 网关启动失败：${WorkBuddyGateway.lastError ?: "未知原因"}")
            }
        }
        if (needProxy && !ProxyHost.isRunning) {
            AppLog.i(TAG, "启动时拉起代理网关")
            if (ProxyHost.ensureRuntime(ctx, { AppLog.i(TAG, "代理网关：$it") })) {
                // 插件必须在宿主进程拉起之前放到位：宿主只在启动时扫描插件目录。
                // rootfs 被重建（升级/重装/运行时重置）后插件目录可能是空的，不补装
                // 就 start 会让宿主在没有插件的情况下起来，之后 begin() 必然 404，
                // 日志里只有「插件未注册该路由」，用户看到的是「凭据在、授权点不动」。
                var pluginsReady = true
                for (p in oauth) {
                    if (OAuthProviders.usesWorkBuddyGateway(p.id)) continue
                    val provider = OAuthProviders.byId(p.id) ?: continue
                    if (!ProxyHost.ensurePlugin(ctx, provider, { AppLog.i(TAG, "代理网关：$it") })) {
                        AppLog.w(TAG, "${p.id} 插件未就位：${ProxyHost.lastError ?: "未知原因"}")
                        pluginsReady = false
                    }
                }
                // 任一家插件没就位都不启动：宿主起来后缺的那家永远拿不到路由，
                // 用户只会看到授权点不动，比不启动更难排查。
                if (!pluginsReady) {
                    AppLog.w(TAG, "插件未就位，跳过代理网关启动")
                } else if (!ProxyHost.start(ctx, { AppLog.i(TAG, "代理网关：$it") })) {
                    AppLog.w(TAG, "代理网关启动失败：${ProxyHost.lastError ?: "未知原因"}")
                }
            } else {
                AppLog.w(TAG, "代理网关运行时不可用，跳过启动")
            }
        }

        // 先在锁外算出目标端点，再进锁做字段级合并：整份快照回写会覆盖并发保存（#318）。
        val targets = mutableMapOf<String, Pair<String, String>>()
        for (p in oauth) {
            val wb = OAuthProviders.usesWorkBuddyGateway(p.id)
            val ready = if (wb) WorkBuddyGateway.isRunning else ProxyHost.isRunning
            if (!ready) {
                val why = if (wb) WorkBuddyGateway.lastError else ProxyHost.lastError
                AppLog.w(TAG, "${p.id} 网关未就绪，保留旧配置 ${p.baseUrl}（${why ?: "未启动"}）")
                continue
            }
            val base = if (wb) WorkBuddyGateway.baseUrl() + "/v1" else ProxyHost.baseUrl() + "/v1"
            val key = if (wb) WorkBuddyGateway.apiKey() else { ProxyHost.initKeys(ctx); ProxyHost.clientKey() }
            targets[p.id] = base to key
        }
        if (targets.isEmpty()) return false
        var changed = 0
        val saved = ProviderStore.update(ctx) { current -> changed = mergeGateway(current, targets) }
        return saved && changed > 0
    }

    /**
     * 只把端点与密钥合并进最新列表，返回改动条数。
     *
     * 刻意不整份回写：调用方拿到的是几秒前的快照，期间设置页可能已经改过名字、
     * 模型或别的供应商，整体 save 会把那些改动静默回滚（#318）。
     */
    fun mergeGateway(
        current: MutableList<ProviderStore.Provider>,
        targets: Map<String, Pair<String, String>>,
    ): Int {
        var changed = 0
        for (p in current) {
            val (base, key) = targets[p.id] ?: continue
            if (p.baseUrl != base || p.apiKey != key) {
                p.baseUrl = base
                p.apiKey = key
                changed++
            }
        }
        return changed
    }

    /**
     * 该供应商的模型清单是否需要按网关此刻的真实列表改写。
     *
     * 两种要修：空清单；以及历史串号留下的「别家前缀」清单。
     * 前缀不匹配但内容与网关一致时不修，否则每次冷启动都白写一遍配置。
     */
    fun needsModelRefresh(
        stored: List<String>,
        live: List<String>,
        prefix: String,
    ): Boolean = needsModelRefresh(stored, live, prefix, emptyList())

    /**
     * 带全部前缀的归属判定（OCR #820）：前缀有嵌套（workbuddy- 是
     * workbuddy-ai- 的前缀），只判 startsWith 会让被别家污染的清单
     * 全部「看似匹配」，串号永远修不掉。与 modelsFor 同一套最长前缀归属。
     */
    fun needsModelRefresh(
        stored: List<String>,
        live: List<String>,
        prefix: String,
        allPrefixes: List<Pair<String, String>>,
    ): Boolean {
        if (live.isEmpty()) return false
        if (stored.isEmpty()) return true
        val mismatched =
            prefix.isNotEmpty() &&
                stored.any { m ->
                    if (allPrefixes.isEmpty()) {
                        !m.startsWith(prefix)
                    } else {
                        val owner = OAuthProviders.ownerOf(m, allPrefixes)
                        // 无主模型按字面前缀判：保持旧行为，不因未知前缀漏修。
                        if (owner == null) !m.startsWith(prefix) else ownerPrefix(owner, allPrefixes) != prefix
                    }
                }
        return mismatched && stored.toSet() != live.toSet()
    }

    private fun ownerPrefix(
        owner: String,
        prefixes: List<Pair<String, String>>,
    ): String? = prefixes.firstOrNull { it.first == owner }?.second

    /** 只把 models 合并进最新列表，返回改动条数（同 #318 的理由）。 */
    fun mergeModels(
        current: MutableList<ProviderStore.Provider>,
        live: Map<String, List<String>>,
    ): Int {
        var changed = 0
        for (p in current) {
            val models = live[p.id] ?: continue
            if (models.isEmpty()) continue
            val next = models.distinct()
            if (p.models.toList() == next) continue
            p.models = next.toMutableList()
            changed++
        }
        return changed
    }

    private const val STARTUP_MODEL_REFRESH_BUDGET_MS = 3_000L
    private const val STARTUP_MODEL_REQUEST_TIMEOUT_MS = 2_000L

    // 只供启动对账使用，不缩短手动登录/轮询时限；复用客户端，同步请求不另起任务。
    private val startupClient by lazy {
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** 连接和每次读取分别限时仍挡不住持续慢速回包，按整次调用的截止时间取消。 */
    internal fun requestStartupModels(
        baseUrl: String,
        key: String,
        timeoutMillis: Long,
    ): List<String>? {
        if (timeoutMillis <= 0L) return null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        return try {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/v1/models")
                    .header("Authorization", "Bearer $key")
                    .header("Connection", "close")
                    .build()
            val call = startupClient.newCall(request)
            if (System.nanoTime() >= deadline) return null
            call.timeout().deadlineNanoTime(deadline)
            call.execute().use { response ->
                if (!response.isSuccessful) return null
                readModelIds(JSONObject(response.body?.string() ?: return null))
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "启动模型请求失败，保留原值：${e.javaClass.simpleName}")
            null
        }
    }

    private fun startupModelsForGateway(
        workBuddy: Boolean,
        timeoutMillis: Long,
    ): List<String>? {
        if (workBuddy) {
            if (!WorkBuddyGateway.isRunning) return null
            return requestStartupModels(WorkBuddyGateway.baseUrl(), WorkBuddyGateway.apiKey(), timeoutMillis)
        }
        if (!ProxyHost.isRunning) return null
        return requestStartupModels(ProxyHost.baseUrl(), ProxyHost.clientKey(), timeoutMillis)
    }

    /** 每个运行中的网关只取一次原始清单；失败不影响另一个网关，超时不采纳迟到结果。 */
    internal fun collectStartupModelUpdates(
        providers: List<ProviderStore.Provider>,
        fetch: (workBuddy: Boolean, timeoutMillis: Long) -> List<String>?,
        clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        budgetMillis: Long = STARTUP_MODEL_REFRESH_BUDGET_MS,
    ): Map<String, List<String>> {
        val deadline = clockMillis() + budgetMillis
        val oauth = providers.filter { it.kind == ProviderStore.ProviderKind.LLM && OAuthProviders.byId(it.id) != null }
        if (oauth.isEmpty()) return emptyMap()
        val allPrefixes = OAuthProviders.all.map { it.id to OAuthProviders.modelPrefix(it) }
        val live = mutableMapOf<String, List<String>>()
        for ((workBuddy, grouped) in oauth.groupBy { OAuthProviders.usesWorkBuddyGateway(it.id) }) {
            val start = clockMillis()
            val timeout = minOf(STARTUP_MODEL_REQUEST_TIMEOUT_MS, deadline - start)
            if (timeout <= 0L) break
            val raw = fetch(workBuddy, timeout) ?: continue
            if (clockMillis() - start >= timeout) continue
            for (p in grouped) {
                val provider = OAuthProviders.byId(p.id) ?: continue
                val models = filterModelsForProvider(raw, p.id, allPrefixes)
                if (clockMillis() >= deadline) return live
                if (needsModelRefresh(p.models, models, OAuthProviders.modelPrefix(provider), allPrefixes)) {
                    live[p.id] = models.distinct()
                }
            }
        }
        return live
    }

    /**
     * 把网关上此刻真实可用的模型回填进 ProviderStore。
     *
     * 这一步是必需的：OAuth 落库时 [save] 用的是当时的模型列表，网关还没注册模型时
     * 会是空数组；之后不刷新，内核的 modelConfigRules 里就永远没有这家供应商的模型，
     * 面板表现就是「供应商在、模型列表空」。手动兼容供应商不受影响。
     *
     * 只回填空清单或纠正历史串号，已有的本家列表不覆盖：用户可能手动改过名字/顺序。
     * 返回被回填的供应商数量。
     */
    private fun refreshStoredModels(ctx: Context): Int {
        // HTTP 不持有 ProviderStore 锁；恢复/备份 gate 仍覆盖读取、请求和字段级合并。
        val live = collectStartupModelUpdates(ProviderStore.load(ctx), ::startupModelsForGateway)
        if (live.isEmpty()) return 0
        var changed = 0
        // 整份快照回写会覆盖刷新期间 save()/ensureStoredGateways() 的改动（#318）。
        ProviderStore.update(ctx) { current -> changed = mergeModels(current, live) }
        if (changed > 0) AppLog.i("OAuthLogin", "回填/纠正 $changed 家供应商的模型列表")
        return changed
    }

    /** 从 ProviderStore 里认出哪些是 OAuth 供应商（按 id 与注册表对应）。 */
    fun oauthProvidersInStore(ctx: Context): List<ProviderStore.Provider> =
        ProviderStore.load(ctx).filter { p -> OAuthProviders.byId(p.id) != null }
}
