package com.coda.mobileui.core

/**
 * OAuth 供应商注册表。
 *
 * 所有供应商共用同一条流水线：装插件 → 起宿主 → 开始登录 → 按形态呈现（二维码 / 跳转链接 /
 * 设备码）→ 轮询结果 → 测试连通 → 落账号。差异只有三处：插件来源、登录呈现形态、测试用什么
 * 接口。把它们收成一张表，加供应商就只是加一条表项，UI 与流程不用改。
 *
 * 插件由 CLIProxyAPI 宿主加载（每个插件编译成该架构的 .so），我们不碰 Go 源码。
 * [Provider.asset] 是 release-asset 的文件名（不是仓库内路径），[Provider.size] 是该压缩包
 * 的确切字节数，下载后按它校验，长度不符一律拒绝安装。
 * [Provider.sha256] 是附件内容的 SHA-256：这些 zip 会被解成 .so 交给网关加载执行，
 * 只按长度校验挡不住等长的恶意替换（OCR #820）。下载路径必须同时过长度与摘要两道。
 */
object OAuthProviders {
    /** 登录时客户端需要呈现什么。 */

    /**
     * 一个 OAuth 供应商。
     *
     * [pluginId] 同时也是宿主的插件标识与模型名前缀来源；[asset] 是该插件 arm64 压缩包在
     * Release 里的附件文件名，与 [downloadUrl] 拼出的地址一致；[size] 是该附件的确切字节数。
     */
    data class Provider(
        val id: String,
        val name: String,
        val vendor: String,
        val pluginId: String,
        val version: String,
        val asset: String,
        val size: Long,
        /** 附件的 SHA-256（小写十六进制）：长度相同但内容被改过的包也要拒（OCR #820）。 */
        val sha256: String,
        val note: String,
        /** 承载网关：默认 CLIProxyAPI + 插件，WorkBuddy 系走独立网关（#345）。 */
        val gateway: Gateway = Gateway.CLIPROXY,
        /** 是否走「浏览器授权 + 粘贴回调地址」的自有链路（#345）。 */
        val browserLoginSubmit: Boolean = false,
    )

    /** 供应商由哪个网关承载。能力判定查表，不再散落硬编码 id 比较（#345）。 */
    enum class Gateway { CLIPROXY, WORKBUDDY }

    /**
     * 全部供应商。顺序即界面顺序，把用户最可能用到的放前面。
     *
     * 版本与校验值来自仓库 release-assets 的实际产物，升级插件时同步改这四条路径类字段。
     */
    val all: List<Provider> =
        listOf(
            Provider(
                id = "workbuddy",
                name = "CodeBuddy",
                vendor = "腾讯",
                pluginId = "workbuddy-provider",
                version = "0.16.5",
                asset = "workbuddy-provider_0.16.5_linux_arm64.zip",
                size = 2_952_859L,
                sha256 = "8a15e0c189f4d22719b9c2f6bbab2513b58eb34cd038f7a7de0bc5dde36363a7",
                note = "国内版与国际版统一入口，签到、积分与故障转移由插件负责",
                gateway = Gateway.WORKBUDDY,
            ),
            Provider(
                id = "workbuddy-ai",
                name = "WorkBuddy AI",
                vendor = "腾讯国际版",
                pluginId = "workbuddy-ai-provider",
                version = "0.1.17",
                asset = "workbuddy-ai-provider_0.1.17_linux_arm64.zip",
                size = 2_938_717L,
                sha256 = "738a3598b8e8b823ff735760d026b0e24d290aa61dad2c7193b60b761a1e77db",
                note = "独立国际站点，扫码登录",
                gateway = Gateway.WORKBUDDY,
            ),
            Provider(
                id = "copilot",
                name = "GitHub Copilot",
                vendor = "GitHub",
                pluginId = "copilot-provider",
                version = "0.1.9",
                asset = "copilot-provider_0.1.9_linux_arm64.zip",
                size = 2_889_990L,
                sha256 = "28156e9704ddb133b619c11793ba760490ab3a4d6c575f0a829716570a843fd3",
                note = "设备码授权，无需密码，订阅额度直连",
            ),
            Provider(
                id = "zcode",
                name = "ZCode",
                vendor = "智谱 BigModel",
                pluginId = "zcode-provider",
                version = "0.1.32",
                asset = "zcode-provider_0.1.32_linux_arm64.zip",
                size = 2_999_216L,
                sha256 = "ce75d7ff550f7bc7eb9c7886608b793924d552a26de119eded6f1dda17296f80",
                note = "Coding Plan 订阅，授权后按 Anthropic 协议转出",
            ),
            Provider(
                id = "qoderwork",
                name = "QoderWork",
                vendor = "阿里 Qoder 国内版",
                pluginId = "qoderwork-provider",
                version = "0.9.44",
                asset = "qoderwork-provider_0.9.44_linux_arm64.zip",
                size = 2_928_644L,
                sha256 = "66eed0cab70c200f094e476b08c8dd438013a7346f8456763e0470d91b970bde",
                note = "设备授权，登录后自动领取试用",
            ),
            Provider(
                id = "qoder-ai",
                name = "Qoder AI",
                vendor = "阿里 Qoder 国际版",
                pluginId = "qoder-ai-provider",
                version = "0.1.24",
                asset = "qoder-ai-provider_0.1.24_linux_arm64.zip",
                size = 2_961_918L,
                sha256 = "59b06300fba5672fb05ef9e8a557e7410563919ce16d56e6f0c3d4d707643a45",
                note = "设备授权，含每日签到",
            ),
            Provider(
                id = "traework",
                name = "TRAE SOLO",
                vendor = "字节跳动",
                pluginId = "traework-provider",
                version = "0.2.14",
                asset = "traework-provider_0.2.14_linux_arm64.zip",
                size = 2_961_476L,
                sha256 = "31eded5c8df7673991dfb23a3571b38a09118ed83860ff3f05e881ef2570a6e8",
                note = "浏览器授权，无需安装桌面端",
                browserLoginSubmit = true,
            ),
            Provider(
                id = "cursor",
                name = "Cursor",
                vendor = "Cursor",
                pluginId = "cursor-provider",
                version = "0.1.6",
                asset = "cursor-provider_0.1.6_linux_arm64.zip",
                size = 3_598_253L,
                sha256 = "4494db85a7582041bd7fa37dfb7d8f10a695547b6e7cd6bd93a9cf83b6579a75",
                note = "会话凭据授权，走 Connect-RPC 转译",
            ),
        )

    /**
     * 按 id 查表。用预先建好的索引而不是 firstOrNull 线性扫描（#346）。
     *
     * 返回 null 表示没有这个 id：能力判定（[usesWorkBuddyGateway]、[usesBrowserLoginSubmit]）
     * 对未知 id 一律按「非专项能力」兜底并记一条警告，而不是抛异常——session 里存的
     * providerId 来自落库时点的表，注册表日后收缩/改名后旧会话仍要能走完通用链路。
     *
     * 重复 id 在索引里取第一条，并由 [registryIssues] 显式报出，不会静默合并（#346）。
     */
    fun byId(id: String): Provider? = index[id]

    /**
     * id → 表项索引。重复 id 保留第一条（first-wins）：
     * 索引是对象初始化器的一部分，若在构建时对重复抛异常，任何首次访问
     * （包括 [registryIssues] 自己）都会以 ExceptionInInitializerError 崩掉，
     * 「自检返回问题列表」的约定反而落空。重复交给 [registryIssues] 报出。
     */
    private val index: Map<String, Provider> =
        buildMap {
            all.forEach { p -> putIfAbsent(p.id, p) }
        }

    /** sha256 字段的合法形态：64 位小写十六进制。 */
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    /**
     * 注册表自检：id/pluginId 唯一、asset 与 pluginId+version 对得上、modelPrefix 可区分，
     * 以及装插件要用的三个字段本身合法（asset 非空、size 为正、sha256 是 64 位小写十六进制）。
     *
     * 这些约束原先没有任何校验，写错一条表项只会表现为「某家供应商莫名不工作」。
     * 返回人类可读的问题列表，空列表表示自检通过（#346）。
     */
    fun registryIssues(): List<String> {
        val issues = mutableListOf<String>()
        all.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach {
            issues += "id 重复：$it"
        }
        all.groupBy { it.pluginId }.filterValues { it.size > 1 }.keys.forEach {
            issues += "pluginId 重复：$it"
        }
        all.forEach { p ->
            // asset 命名约定：<pluginId>_<version>_linux_arm64.zip
            // 前缀必须同时对上 pluginId 与 version（OCR low #829）：只比 pluginId 时，
            // 升了 version 却忘改 asset/size 会静默通过自检，正是这次审计要抓的配置错误。
            val expectedPrefix = "${p.pluginId}_${p.version}_"
            if (p.asset.isEmpty()) {
                issues += "asset 为空：${p.id}"
            }
            if (!p.asset.startsWith(expectedPrefix)) {
                issues += "asset 与 pluginId+version 不匹配：${p.id} → ${p.asset}（应为 ${expectedPrefix}…）"
            }
            if (!p.asset.endsWith("_linux_arm64.zip")) {
                issues += "asset 架构后缀异常：${p.id} → ${p.asset}"
            }
            // 这三个字段是装插件的闸门（size 与 sha256 挡住等长恶意替换，OCR #820），
            // 写错只会在安装时才炸——趁自检把格式/取值先抓出来。
            if (p.size <= 0) {
                issues += "size 非法（须为正数）：${p.id} → ${p.size}"
            }
            if (!SHA256_HEX.matches(p.sha256)) {
                issues += "sha256 不是 64 位小写十六进制：${p.id} → ${p.sha256}"
            }
        }
        // 前缀两两之间不能相等；包含关系是允许的（ownerOf 按最长匹配处理）。
        val prefixes = all.map { modelPrefix(it) }
        prefixes.groupBy { it }.filterValues { it.size > 1 }.keys.forEach {
            issues += "modelPrefix 重复，无法区分归属：$it"
        }
        return issues
    }

    private const val TAG = "OAuthProviders"

    /**
     * 这个供应商是否走独立的 WorkBuddy 网关（[WorkBuddyGateway]）。
     *
     * CodeBuddy（国内 workbuddy / 国际 workbuddy-ai）改由 workbuddy2api 承载：
     * 它自带账号池调度（权重选号、熔断、冷却、积分保底），而插件版是「粘性单账号」，
     * 池子再完善也只有一个号可轮换。其余六家仍走 CLIProxyAPI + 插件，不受影响。
     */
    fun usesWorkBuddyGateway(id: String): Boolean {
        val p = byId(id)
        if (p == null) {
            // 未知 id（手误、表项被删）按「非 WorkBuddy」兜底走通用链路并记警告：
            // 这里若抛异常，旧会话轮询会直接崩；静默不记又查不出配置错误。
            AppLog.w(TAG, "usesWorkBuddyGateway：未知的供应商 id：$id，按通用链路兜底")
        }
        return p?.gateway == Gateway.WORKBUDDY
    }

    /**
     * 这个供应商是否走「浏览器授权 + 粘贴回调地址」的自有链路。
     *
     * 目前只有 TRAE SOLO。它的授权页不是标准 OAuth 重定向：
     *   · 回调必须是 loopback 主机且路径正好 /authorize（白名单硬要求）；
     *   · 跳回来时不带 ?code=&state=，授权码藏在 authCodeInfo 这个 JSON 参数里；
     *   · 那个 127.0.0.1 地址没人监听，上游的设计是让用户把地址栏里的 URL
     *     复制出来贴回面板。
     *
     * 通用链路（`<pluginId>-auth-url` + get-auth-status 轮询）对它无效，
     * 必须走插件自己的 /browser-login/start 与 bridge 页。
     */
    fun usesBrowserLoginSubmit(id: String): Boolean {
        val p = byId(id)
        if (p == null) {
            // 同 [usesWorkBuddyGateway]：未知 id 兜底为 false 并记警告，让配置错误可查。
            AppLog.w(TAG, "usesBrowserLoginSubmit：未知的供应商 id：$id，按通用链路兜底")
        }
        return p?.browserLoginSubmit == true
    }

    /**
     * 模型名归属：命中多个前缀时归最长的那一家。
     *
     * 前缀是「插件标识去掉 -provider」，天然有包含关系：`trae-` 是 `traework-` 的前缀。
     * 只判 startsWith 会让短前缀把长前缀的模型一起吞掉，授权 A 却把 B 的模型写进配置。
     */
    fun ownerOf(
        model: String,
        prefixes: List<Pair<String, String>>,
    ): String? =
        prefixes
            .filter { it.second.isNotEmpty() && model.startsWith(it.second) }
            .maxByOrNull { it.second.length }
            ?.first

    /** 插件在磁盘上的文件名：宿主按 `.so` 扫描插件目录。 */
    fun pluginFile(provider: Provider): String = provider.pluginId + ".so"

    /**
     * 插件压缩包的真实下载地址。
     *
     * 产物挂在 GitHub Release 上（tag 形如 `workbuddy-provider-v0.16.5`），**不在仓库文件里**。
     * 早先按 `main/release-assets/...` 拼路径是错的，取回来是 14 字节的 404 页，
     * 表现就是"网关起不来"。这里按 Release 规则拼，`asset` 只留文件名。
     *
     * 注意：正常路径根本走不到这里——八家的 arm64 插件都已随包发布，`ensurePlugin`
     * 先从 assets 取。这个地址只在将来加了新平台、还没打进包时兜底用。
     */
    fun downloadUrl(provider: Provider): String =
        "https://github.com/luode0320/cpa-workbuddy-plugin/releases/download/" +
            provider.pluginId + "-v" + provider.version + "/" + provider.asset

    /**
     * OAuth 供应商的模型名统一带前缀，避免与用户自填的供应商撞名。
     *
     * 前缀取插件标识去掉 `-provider` 后缀，和插件自己生成的模型名保持一致。
     */
    fun modelPrefix(provider: Provider): String = provider.pluginId.removeSuffix("-provider") + "-"
}
