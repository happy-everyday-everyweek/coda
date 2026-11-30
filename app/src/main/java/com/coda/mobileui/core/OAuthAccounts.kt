package com.coda.mobileui.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * OAuth 账号管理。
 *
 * 一个平台可以登录多个账号，这些账号不由我们保存——插件在登录成功时按账号 UID 写成独立的
 * 凭据文件（`workbuddy-<uid>.json`），宿主统一托管。所以这里不是自己记账，而是每次向宿主
 * 问一遍：当前有哪些账号、各自健康与否、签到签了没有。
 *
 * 账号的唯一标识是宿主给的 `auth_index`，它同时也是签到、成长中心、删除这些操作的入参。
 * 不要用登录顺序或昵称去认账号，宿主重启后 auth_index 可能变化，也不保证稳定。
 *
 * 各家插件的账号能力并不一致：只有实现了账号面板的插件才有 `/accounts` 与 `/checkin`，
 * 其余家只能列出凭据文件。所以能力要按插件探测，界面据此决定显示哪些按钮。
 */
object OAuthAccounts {
    /**
     * 能力探测缓存：按 provider 缓存，避免每次刷新都串行发 7 次探测请求。
     *
     * 只缓存**完整且至少有一项能力**的正结果（#748）：404（插件还没装/没加载）
     * 与超时短路得到的全 false 是负结果/部分结果，缓存它们会把「暂不支持」
     * 钉死到重启。负结果每次都重探，插件装好后下一次刷新就能拿到真值。
     * 正结果带 TTL：插件更新/网关重启后能力可能变化，10 分钟后重探。
     */
    private val capabilityCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Capabilities>>()
    private const val CAPABILITY_TTL_MS = 10 * 60_000L

    /** 插件安装/更新、网关重启时调用：全部能力缓存立即失效（#748）。 */
    fun invalidateCapabilities() {
        capabilityCache.clear()
    }

    /**
     * 只有完整探测出的正结果才值得缓存。
     *
     * 按 routes 判而不是逐个布尔旗标（OCR r8 medium）：探测确认到的每条路由
     * 都会映射到某个能力，只实现 /enable+/disable 或 /checkin/config 的插件
     * 同样是完整正结果；枚举旗标会随 Capabilities 增长漏字段。
     */
    internal fun cacheable(
        reachable: Boolean,
        caps: Capabilities,
    ): Boolean = reachable && caps.routes.isNotEmpty()

    /** 一个已登录账号。字段取自插件 dashboard，缺失的一律给默认值。 */
    data class Account(
        /** 宿主侧账号索引，所有账号操作都用它。 */
        val authIndex: String,
        val authId: String,
        val name: String,
        val nickname: String,
        /** cn 或 global，决定计费域；空表示插件没给。 */
        val region: String,
        val plan: String,
        val status: String,
        /** 被手动或生命周期策略停用。 */
        val disabled: Boolean,
        /** 额度耗尽。 */
        val exhausted: Boolean,
        /** 剩余额度低于安全红线，调度会尽量避开。 */
        val lowCredits: Boolean,
        /** 是否当前选中的路由卡。 */
        val selected: Boolean,
        /** 定时探活失败但仍有额度。 */
        val testFailed: Boolean,
        /** 剩余额度（credits 汇总，可能为空表示未拉到）。 */
        val creditsRemain: Long,
        val creditsUsed: Long,
        val creditsSize: Long,
        /** 今天是否已签到。 */
        val todayCheckedIn: Boolean,
        /** 连续签到天数。 */
        val streakDays: Long,
        /** 今日签到所得。 */
        val todayCredit: Long,
        /** 签到累计所得。 */
        val totalCheckinCredit: Long,
        /** 本周已签到天数。 */
        val weekCheckinDays: Long,
        /** 是否处于冷却中。 */
        val cooling: Boolean,
        /** 冷却截止时间（unix 秒），0 表示没在冷却。 */
        val coolUntil: Long,
        /** 累计成功请求数。 */
        val success: Long,
        /** 累计失败请求数。 */
        val failed: Long,
        /** 插件返回的错误，非空说明这一行数据没取全。 */
        val error: String,
    ) {
        /** 账号健康度，界面直接用它上色。 */
        val health: Health
            get() =
                when {
                    disabled -> Health.DISABLED

                    exhausted -> Health.EXHAUSTED

                    // 插件说在冷却但没给截止时间时也要按冷却显示，否则会误报成正常。
                    cooling && (coolUntil <= 0 || coolUntil * 1000 > System.currentTimeMillis()) -> Health.COOLING

                    testFailed -> Health.SUSPECT

                    lowCredits -> Health.LOW

                    error.isNotEmpty() -> Health.UNKNOWN

                    else -> Health.GOOD
                }

        /** 展示名：昵称优先，其次账号标签，最后退回索引。 */
        val title: String
            get() = nickname.ifEmpty { name.ifEmpty { authId.ifEmpty { authIndex } } }

        /** 剩余额度占总量的比例，0..1；总量未知时返回 -1。 */
        val creditsRatio: Float
            get() = if (creditsSize > 0) (creditsRemain.toFloat() / creditsSize).coerceIn(0f, 1f) else -1f
    }

    enum class Health { GOOD, LOW, COOLING, SUSPECT, EXHAUSTED, DISABLED, UNKNOWN }

    /**
     * 插件支持哪些账号操作。
     *
     * 这里必须逐家试探，不能像早先那样"有面板就全都有"。实测各家差别很大：
     * qoderwork 有 `/claim-pro` 与 `/clear-cooldown`，traework 有 `/enable`、`/disable`、
     * `/lifecycle`，copilot 只有 `/disable`、`/enable`，zcode 有 `/claim`。
     * 宿主不公布插件的路由表，只能靠打一条请求看是否 404。
     */
    data class Capabilities(
        /** 有 `/accounts` 面板，能拿到健康度与签到状态。 */
        val panel: Boolean,
        /** 有 `/checkin`，能手动签到。 */
        val checkin: Boolean,
        /** 有 `/growth` 或 `/claim` 这类活动领取。 */
        val growth: Boolean,
        /** 有 `/refresh`，能刷新额度。 */
        val refresh: Boolean,
        /** 有 `/keepalive`，能手动续令牌。 */
        val keepalive: Boolean,
        /** 有 `/claim-pro`（Qoder 系的专业版权益领取）。 */
        val claimPro: Boolean = false,
        /** 有 `/clear-cooldown`，可手动清冷却。 */
        val clearCooldown: Boolean = false,
        /** 有 `/enable` 与 `/disable`，可手动启停账号。 */
        val enableDisable: Boolean = false,
        /** 有 `/checkin/config`，有自动签到可开关。 */
        val checkinConfig: Boolean = false,
        /** 有 `/trial`，国际版可领一次性试用包。 */
        val trial: Boolean = false,
        /**
         * 实际探到的活动领取路由。
         *
         * 各家用不同名字：CodeBuddy 是 growth，Qoder 是 claim-pro，ZCode 是 claim。
         * 记录具体命中哪几条，界面才能给出准确的动作名而不是笼统的「领取奖励」。
         */
        val growthRoutes: Set<String> = emptySet(),
        /** 有 `/unfreeze`，可解冻被上游风控冻结的账号。 */
        val unfreeze: Boolean = false,
        /** 从面板读到的全部路由，界面上可以用来判断"这个平台还有什么"。 */
        val routes: Set<String> = emptySet(),
    )

/**
     * 从插件面板 HTML 里读出它实现了哪些路由。
     *
     * 判据不是平台名字，也不是"有面板就什么都有"（早先那版就错在这），而是面板脚本里
     * 实际调用的路由。面板脚本的写法是 `api("/checkin")`、`api("/models?auth_index=")`，
     * 所以只认 `api("` 后面那一段，避免把页面里的静态资源路径也算进来。
     *
     * 为什么不用 POST 空 body 逐条试探：不少插件把"auth_index 为空"定义为对全部账号执行，
     * 探一条 /disable 就会真的把整平台的账号停掉。这种探测方式有副作用，不能用。
     */
    private fun parseRoutes(html: String): Set<String> {
        val out = mutableSetOf<String>()
        val regex = Regex("""api\(\s*["'](/[^"']*)["']""")
        for (m in regex.findAll(html)) {
            // 查询串与末尾斜杠与路由表无关。
            val path = m.groupValues[1].substringBefore('?').trimEnd('/')
            if (path.isNotEmpty()) out += path
        }
        return out
    }

    /** 一次操作的结果，界面直接拿去提示。 */
    data class Outcome(
        val ok: Boolean,
        val message: String,
    )

    /** 管理接口前缀。插件把路由挂在 `plugins/<pluginId>` 下。 */
    private fun base(provider: OAuthProviders.Provider): String = "/v0/management/plugins/${provider.pluginId}"

    /**
     * 探测插件支持哪些账号操作。
     *
     * 分两个来源，先读面板再补验证：
     *
     * 一是插件自带的面板 HTML，它就是一张路由清单（脚本里 `api("/xxx")` 调的就是实现的）。
     * 但面板只覆盖它自己用到的路由，比如 `keepalive` 只会自动跑、面板不显示，就不在里面。
     * 所以二是对这类"面板未必提到"的路由单独发一条只读的 GET 验证：GET 打写接口只会 404，
     * 不会产生副作用，可以安全地用来判断存在性。
     *
     * 绝不能用 POST 空 body 去试：不少插件把"auth_index 为空"定义为对全部账号执行，
     * 探一条 /disable 就会真的把整平台的账号停掉。
     */
    fun capabilities(
        ctx: Context,
        provider: OAuthProviders.Provider,
    ): Capabilities {
        val cacheKey = "${provider.id}:${provider.pluginId}"
        capabilityCache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.first < CAPABILITY_TTL_MS) return entry.second
            // 双参 remove（OCR r8 low）：只删自己观察到的过期条目，
            // 别的线程刚插入的新鲜结果不能被顺手清掉。
            capabilityCache.remove(cacheKey, entry)
        }
        // 时间戳取探测**开始**时刻而不是写入时刻（OCR r1）：两个线程同时未命中、各自探测时，
        // 先开始的那次可能后写完；按写入时刻计时会让更旧的结果再多活一个完整 TTL。
        val probedAt = System.currentTimeMillis()
        val html = ProxyHost.resourceText(ctx, "/v0/resource/plugins/${provider.pluginId}/panel")
        val panelRoutes = if (html == null) emptySet() else parseRoutes(html)

        // 主机不可达（null）之后继续探测没有意义：直接短路，避免 7 次超时串联。
        var reachable = true

        // 面板没提到、但可能存在的路由，用 GET 探测真值。GET 不会有副作用。
        fun exists(path: String): Boolean {
            if (!reachable) return false
            if (panelRoutes.contains(path)) return true
            val code = ProxyHost.managementStatus(ctx, base(provider) + path, "GET", null)
            if (code == null) {
                reachable = false
                return false
            }
            // 只有 2xx 与“路由存在但拒绝方法/参数”的状态码算存在；401/403/429/5xx 是未知，不是能力。
            return code in 200..299 || code == 400 || code == 405 || code == 422
        }

        // /accounts 只探测一次（OCR low #829）：下面还要用它决定是否把路由加进集合，
        // 再调一次 exists 会多打一次 GET。
        val accountsProbed = panelRoutes.contains("/accounts") || exists("/accounts")
        if (panelRoutes.isEmpty() && !accountsProbed) {
            // 全 false 负结果永不缓存（#748）：直接返回，不挂缓存钩子。
            return Capabilities(
                panel = false,
                checkin = false,
                growth = false,
                refresh = false,
                keepalive = false,
            )
        }

        val routes = mutableSetOf<String>()
        routes += panelRoutes
        // 短路分支里若已用 GET 确认过 /accounts，也要计入路由集：
        // panel 现在由 routes 推导，漏掉它会让「面板不提到 accounts 但接口存在」的平台被判成无面板。
        if (accountsProbed) routes += "/accounts"
        // 面板外的关键路由逐个确认，确认到才加入能力集。
        for (path in listOf("/keepalive", "/enable", "/disable", "/claim", "/claim-pro", "/clear-cooldown", "/unfreeze", "/delete")) {
            if (exists(path)) routes += path
        }

        val probed = capabilitiesFrom(routes)
        if (cacheable(reachable, probed)) {
            // 并发刷新时两边都会未命中、各自探测；只在新结果不比已有条目旧时写入，
            // 先开始的慢线程不能把后开始的新结果覆盖成旧数据（OCR r1）。
            capabilityCache.compute(cacheKey) { _, old ->
                if (old != null && old.first > probedAt) old else probedAt to probed
            }
        }
        return probed
    }

    /**
     * 由确认到的路由推导能力集。
     *
     * 与探测过程分开，是为了能在 JVM 上直接断言口径：哪些路由算面板、
     * 哪些算活动领取、启停为什么必须成对，都不必起网关就能验证。
     */
    fun capabilitiesFrom(routes: Set<String>): Capabilities =
        Capabilities(
            // 只有确认存在 /accounts 才算有账号面板：硬编码 true 会让只实现 /models 的插件
            // 也显示账号管理入口，而 list() 会静默回退到宿主凭据列表（#305）。
            panel = routes.contains("/accounts"),
            checkin = routes.contains("/checkin"),
            // claim-pro 也是一种活动领取，漏了它 Qoder 就没有入口（#306）。
            growth = routes.contains("/growth") || routes.contains("/claim") || routes.contains("/claim-pro"),
            refresh = routes.contains("/refresh"),
            keepalive = routes.contains("/keepalive"),
            claimPro = routes.contains("/claim-pro"),
            clearCooldown = routes.contains("/clear-cooldown") || routes.contains("/unfreeze"),
            // 启停要两个都有才有意义，只实现一个的平台不显示开关。
            enableDisable = routes.contains("/enable") && routes.contains("/disable"),
            checkinConfig = routes.contains("/checkin/config"),
            trial = routes.contains("/trial"),
            growthRoutes =
                buildSet {
                    if (routes.contains("/growth")) add("growth")
                    if (routes.contains("/claim")) add("claim")
                    if (routes.contains("/claim-pro")) add("claim-pro")
                },
            unfreeze = routes.contains("/unfreeze"),
            // 快照一份：传进来的往往是探测用的 MutableSet，直接存引用会让缓存里的
            // 能力对象随外部集合一起变，Capabilities 就不再是不可变值（OCR r1）。
            // 注意不能用 toSet()：stdlib 对已经是 Set 的接收者原样返回，对 MutableSet
            // 是空操作；LinkedHashSet(...) 才会真正复制一份。
            routes = LinkedHashSet(routes),
        )

    /**
     * 列出该平台上已登录的账号。
     *
     * 优先用插件的 `/accounts`，它带健康度、额度与签到状态。插件没这个面板时，退回宿主的
     * `/v0/management/auth-files`——那里能列出凭据文件，但没有签到信息。
     */
    fun list(
        ctx: Context,
        provider: OAuthProviders.Provider,
    ): List<Account> {
        ProxyHost.managementJson(ctx, base(provider) + "/accounts")?.let { body ->
            val payload = body.optJSONObject("data") ?: body
            val array = payload.optJSONArray("accounts")
            if (array != null) {
                val out = mutableListOf<Account>()
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { item ->
                        // 空 auth_index 的行不能进列表（OCR #820）：签到会拿它直接调
                        // checkin，插件把空索引理解为「整个平台」，一键扇出全部账号。
                        if (item.optString("auth_index").isNotBlank()) out += parseAccount(item)
                    }
                }
                return out
            }
        }
        return listFromHost(ctx, provider)
    }

    /**
     * 从宿主的凭据文件列表里挑出属于该插件的账号。
     *
     * 宿主把 provider 字段写成插件的 provider 名，和 pluginId 相比少了 `-provider` 后缀，
     * 两种形态都兜一下，避免换插件版本后认不出来。
     */
    private fun listFromHost(
        ctx: Context,
        provider: OAuthProviders.Provider,
    ): List<Account> {
        val body = ProxyHost.managementJson(ctx, "/v0/management/auth-files") ?: return emptyList()
        val array: JSONArray = (body.optJSONObject("data") ?: body).optJSONArray("files") ?: return emptyList()
        val wanted = mutableSetOf(provider.pluginId, provider.pluginId.removeSuffix("-provider"), provider.id)
        // 文件名归属按最长前缀算：插件前缀之间有包含关系（workbuddy 是 workbuddy-ai 的前缀），
        // 只判 startsWith 会让 workbuddy 认领 workbuddy-ai-<uid>.json，签到/删除/启停就全打到
        // 别家账号上。候选集取注册表里全部插件前缀，命中最长的那家才算主人（OCR r1）。
        val prefixes =
            buildSet {
                addAll(wanted)
                OAuthProviders.all.forEach {
                    add(it.pluginId)
                    add(it.pluginId.removeSuffix("-provider"))
                    add(it.id)
                }
                remove("")
            }
        val out = mutableListOf<Account>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val type = item.optString("provider").ifEmpty { item.optString("type") }
            val name = item.optString("name")
            // provider 字段匹配不上时，再看文件名是否以插件名加分隔符开头（workbuddy-<uid>.json）。
            // 归属取最长命中的前缀，短前缀因此不会跨到别家（OCR r1）。
            val owner =
                prefixes
                    .filter { name == it || name.startsWith("$it-") || name.startsWith("$it.") }
                    .maxByOrNull { it.length }
            val matches = type in wanted || (owner != null && owner in wanted)
            if (!matches) continue
            val authIndex = item.optString("auth_index")
            // 空 authIndex 的账号无法定位：所有操作都会被插件理解为“整个平台”。
            if (authIndex.isBlank()) continue
            out +=
                Account(
                    authIndex = authIndex,
                    authId = item.optString("id"),
                    name = name,
                    nickname = item.optString("label").ifEmpty { name },
                    region = "",
                    plan = "",
                    status = item.optString("status"),
                    disabled = item.optBoolean("disabled"),
                    exhausted = false,
                    lowCredits = false,
                    selected = false,
                    // 宿主的 unavailable 只是「当前不可用」的开关，没有截止时间。不能拿它冒充
                    // 带期限的冷却：coolUntil 只能是 0，界面会把这种行一直显示成「冷却即将结束」。
                    // 改按探活失败（SUSPECT）呈现，与真正有期限的冷却区分开（OCR r1）。
                    testFailed = item.optBoolean("unavailable"),
                    creditsRemain = 0,
                    creditsUsed = 0,
                    creditsSize = 0,
                    todayCheckedIn = false,
                    streakDays = 0,
                    todayCredit = 0,
                    totalCheckinCredit = 0,
                    weekCheckinDays = 0,
                    // 宿主没有冷却截止时间，这里一律不置冷却；不可用改由上面的 testFailed 表达，
                    // 保持 coolUntil == 0 就是「没在冷却」的字段语义（OCR r1）。
                    cooling = false,
                    coolUntil = 0,
                    success = item.optLong("success"),
                    failed = item.optLong("failed"),
                    error = "",
                )
        }
        return out
    }

    /** 解析插件 dashboard 的一行。字段名取自插件 `panel.go` 的 `wbAccount`。 */
    private fun parseAccount(o: JSONObject): Account {
        val credits = o.optJSONObject("credits")
        val checkin = o.optJSONObject("checkin")
        return Account(
            authIndex = o.optString("auth_index"),
            authId = o.optString("auth_id"),
            name = o.optString("name"),
            nickname = o.optString("nickname"),
            region = o.optString("region"),
            plan = o.optString("plan"),
            status = o.optString("status"),
            disabled = o.optBoolean("disabled"),
            exhausted = o.optBoolean("exhausted"),
            lowCredits = o.optBoolean("low_credits"),
            selected = o.optBoolean("selected"),
            testFailed = o.optBoolean("test_failed"),
            creditsRemain = credits?.optLong("total_remain") ?: 0L,
            creditsUsed = credits?.optLong("total_used") ?: 0L,
            creditsSize = credits?.optLong("total_size") ?: 0L,
            todayCheckedIn = checkin?.optBoolean("today_checked_in") ?: false,
            streakDays = checkin?.optLong("streak_days") ?: 0L,
            todayCredit = checkin?.optLong("today_credit") ?: 0L,
            totalCheckinCredit = checkin?.optLong("total_credits") ?: 0L,
            weekCheckinDays = checkin?.optLong("week_checkin_days") ?: 0L,
            cooling = o.optBoolean("cooling"),
            coolUntil = o.optLong("cool_until"),
            success = o.optLong("success"),
            failed = o.optLong("failed"),
            error = if (o.isNull("error")) "" else o.optString("error"),
        )
    }

    /**
     * 手动签到。
     *
     * 传 [authIndex] 只签这一个；传空字符串签全部账号（插件按批量模式扇出，并发上限 4）。
     * 这是幂等的：当天已签过的账号会直接被上游拒掉，不会重复发放。
     */
    fun checkin(
        ctx: Context,
        provider: OAuthProviders.Provider,
        authIndex: String,
    ): Outcome {
        val body = JSONObject().put("auth_index", authIndex).toString()
        val res =
            ProxyHost.managementJson(
                ctx,
                base(provider) + "/checkin",
                method = "POST",
                body = body,
            ) ?: return Outcome(false, "无法连接网关")

        return readCheckinOutcome(res)
    }

    /**
     * 读签到结果。
     *
     * 插件的返回契约：失败时是 `{error}`；成功时是 `{results: [...], summary: {...}}`。
     * 每项结果字段是 `success` 而不是 `ok`，并且 `skipped`+`reason` 标出「今天已签」与
     * 「国际版不支持签到」这两种非失败情况。批量时看 summary 的计数更省事。
     */
    fun checkinOutcome(res: JSONObject): Outcome = readCheckinOutcome(res)

    private fun readCheckinOutcome(res: JSONObject): Outcome {
        val payload = res.optJSONObject("data") ?: res
        if (!payload.isNull("error")) payload.optString("error").takeIf { it.isNotEmpty() }?.let { return Outcome(false, describeError(it)) }
        val results = payload.optJSONArray("results") ?: return Outcome(true, "已签到")
        if (results.length() == 0) return Outcome(true, "没有可签到的账号")

        // 单账号时把插件原话带出来，用户最关心"到底签上没有"。
        if (results.length() == 1) {
            val item = results.optJSONObject(0) ?: return Outcome(true, "已签到")
            if (!item.isNull("error")) item.optString("error").takeIf { it.isNotEmpty() }?.let { return Outcome(false, describeError(it)) }
            val reason = item.optString("reason")
            val message = item.optString("message")
            return when (reason) {
                // 今天签过了，不算失败。
                "already" -> {
                    Outcome(true, "今天已经签过了")
                }

                // 国际版账号走加油包，属于「不适用」而不是失败，与批量 summary 的 skipped_global 保持一致（#307）。
                "global" -> {
                    Outcome(true, message.ifEmpty { "国际版账号不支持签到" })
                }

                else -> {
                    if (item.optBoolean("success")) {
                        val credit = item.optLong("credit").let { if (it == 0L) item.optLong("today_credit") else it }
                        Outcome(true, if (credit > 0) "签到成功，获得 $credit" else "签到成功")
                    } else {
                        Outcome(false, message.ifEmpty { "签到失败" })
                    }
                }
            }
        }

        // 批量：summary 里 already 与 skipped_global 是分开计数的，都要算进"不是失败"。
        val summary = payload.optJSONObject("summary")
        if (summary != null) {
            val success = summary.optInt("success")
            val already = summary.optInt("already")
            val global = summary.optInt("skipped_global")
            val fail = summary.optInt("fail")
            val parts = mutableListOf<String>()
            if (success > 0) parts += "$success 个签到成功"
            if (already > 0) parts += "$already 个今天已签"
            if (global > 0) parts += "$global 个国际版不支持"
            if (fail > 0) parts += "$fail 个失败"
            return Outcome(fail == 0, if (parts.isEmpty()) "没有可签到的账号" else parts.joinToString("，"))
        }

        // 没有 summary 就自己数一遍。
        var ok = 0
        var skipped = 0
        var failed = 0
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val reason = item.optString("reason")
            if (!item.isNull("error") && item.optString("error").isNotEmpty()) {
                failed++
            } else if (item.optBoolean("success")) {
                ok++
            } else if (reason == "already" || reason == "global") {
                // 与 summary 口径一致：已签到与国际版不支持都不是失败。
                skipped++
            } else {
                failed++
            }
        }
        val parts = mutableListOf<String>()
        if (ok > 0) parts += "$ok 个成功"
        if (skipped > 0) parts += "$skipped 个无需操作"
        if (failed > 0) parts += "$failed 个失败"
        return Outcome(failed == 0, if (parts.isEmpty()) "没有可签到的账号" else parts.joinToString("，"))
    }

    /** 把插件返回的英文错误压成一句能看懂的话，认不出就原样带出。 */
    private fun describeError(raw: String): String =
        when {
            raw.contains("no matching account") -> "没有找到该账号，可能已失效"
            raw.contains("already checked") || raw.contains("already_checkin") -> "今天已经签过了"
            else -> raw
        }
}
