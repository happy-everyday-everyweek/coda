package com.coda.mobileui.core

import android.content.Context
import com.coda.mobileui.BuildConfig
import org.json.JSONObject

/**
 * 应用内更新的「查」这一半：判定该去哪个渠道取、取到什么、要不要提醒。
 *
 * ## 渠道隔离（用户要求：dev 只拿 dev，发行版只拿发行版）
 * 渠道由 BuildConfig.UPDATE_CHANNEL 决定，build.gradle.kts 按 buildType 写入，
 * 不解析 versionName（`0.8.4-core` 这类后缀一旦改名就静默失效）：
 *  - dev 包（debug 变体）只认固定 tag `dev-latest` 下的 `update-dev.json`
 *  - 发行包（release 变体）只认 `releases/latest/download/update.json`
 *
 * `releases/latest` 在接口语义上就会跳过 prerelease，而 dev-latest 恰好是 prerelease，
 * 所以「发行版拿不到 dev 包」是接口保证的，不是我们额外做的过滤。
 *
 * ## 为什么以清单为主
 * 版本清单由 CI 随 Release 上传，直接写明 versionCode、sha256、大小、更新说明。
 * 相比解析 GitHub API：
 *  1. versionCode 是构建时写死的真实值，无从 tag 字符串猜的问题
 *  2. 下载完整性有 sha256 可校验
 *  3. 走 releases/.../download/ 是静态下载，不消耗 API 的 60 次/小时限额
 *
 * ## 版本比较
 * 一律用 versionCode。versionName 有过 `0.8.4-core` 这种带后缀形态，语义比较不可靠；
 * versionCode 单调递增，是覆盖安装的硬依据。
 */
internal object UpdateChecker {
    /** dev 渠道固定 tag，由 dev-prerelease.yml 维护，永远只有这一个。 */
    private const val DEV_TAG = "dev-latest"

    /** 日志标签。 */
    private const val TAG = "UpdateChecker"

    /** 与 WebUiHost 保持一致。 */
    private const val REPO = "happy-everyday-everyweek/coda"

    /** dev 渠道清单。 */
    private const val DEV_MANIFEST_URL =
        "https://github.com/$REPO/releases/download/$DEV_TAG/update-dev.json"

    /** 正式渠道清单。 */
    private const val RELEASE_MANIFEST_URL =
        "https://github.com/$REPO/releases/latest/download/update.json"

    /** 当前构建所属渠道：`dev` 或 `release`。 */
    val channel: String
        get() = BuildConfig.UPDATE_CHANNEL

    val currentVersionCode: Int
        get() = BuildConfig.VERSION_CODE

    val currentVersionName: String
        get() = BuildConfig.VERSION_NAME

    /** 渠道中文名，用于界面文案。 */
    val channelLabel: String
        get() = labelOf(channel)

    fun labelOf(ch: String): String = if (ch == "dev") "开发预览版" else "正式发行版"

    /** 是否 dev 构建。 */
    val isDevBuild: Boolean
        get() = channel == "dev"

    /**
     * 一次查询的结论。查询失败不是异常，一律 ok=false 并带原因。
     *
     * 成功时 [Result.channel] 与当前构建渠道一致。
     */
    data class Result(
        val ok: Boolean,
        val hasUpdate: Boolean = false,
        val versionCode: Int = 0,
        val versionName: String = "",
        /** 候选版本所属渠道：`dev` 或 `release`。 */
        val channel: String = "",
        val tag: String = "",
        val notes: String = "",
        val apkUrl: String = "",
        val apkSize: Long = 0,
        val sha256: String? = null,
        val publishedAt: String = "",
        val error: String? = null,
    )

    /** 查询当前渠道的最新版本。同步执行，须在后台线程调用。 */
    fun check(
        ctx: Context,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
    ): Result {
        val headers =
            mapOf(
                "User-Agent" to "Coda-Android",
                "Accept" to "*/*",
                // 清单可能被中间代理缓存，带 no-cache 让每次都问源站。
                "Cache-Control" to "no-cache",
            )

        // OCR #819：清单只信官方域名（UpdateTrust），排名里最多只有 github 直连
        // 一条能过 trustedManifestUrl——为一份注定被丢弃的顺序去 TCP-ping 全部
        // ~26 个镜像纯属每次检查白付几秒延迟。这里不再 rank，官方 URL 直取。
        val net = MirrorScoreboard.currentNet(ctx)
        return checkChannel(channel, currentVersionCode, onLog, cancel) { url ->
            httpGet(ctx, url, headers, net, cancel)
        }
    }

    /** 每个渠道只发布一份最新清单。两条构建线包名和签名都不同，不能按全局最大版本号选包或跨渠道兜底。 */
    internal fun checkChannel(
        channel: String,
        currentVersionCode: Int,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
        fetch: (String) -> JSONObject?,
    ): Result {
        val url =
            when (channel) {
                "dev" -> DEV_MANIFEST_URL
                "release" -> RELEASE_MANIFEST_URL
                else -> return Result(false, error = "未知更新渠道")
            }
        onLog("查询${labelOf(channel)}版本清单")
        val manifest =
            try {
                fetch(url)
            } catch (e: java.util.concurrent.CancellationException) {
                onLog("清单获取已取消：${e.message ?: channel}")
                return Result(false, error = "检查已取消")
            }
        if (cancel?.isCancelled == true) return Result(false, error = "检查已取消")
        val latest =
            manifest?.let { parseManifest(it, channel) }
                ?: return Result(false, error = "无法获取${labelOf(channel)}版本信息，请稍后重试")
        val hasUpdate = latest.versionCode > currentVersionCode
        AppLog.i(
            TAG,
            "$channel 清单：${latest.versionCode}(${latest.versionName}) 本地=$currentVersionCode" +
                " => ${if (hasUpdate) "有更新" else "已最新"}",
        )
        return latest.copy(hasUpdate = hasUpdate)
    }

    /**
     * 解析 CI 发布的版本清单。
     *
     * 期望字段：tag / channel / versionCode / versionName / apkUrl / size / sha256 / notes
     * 缺 versionCode 或 apkUrl 就判为无效——这两个字段没有可替代来源。
     *
     * [expectedChannel] 是这份清单应属于的渠道，只用来兜底校验：清单里的 channel
     * 与它不一致说明被放错了位置（例如 update-dev.json 传到了正式 Release），
     * 一律丢弃，避免把 dev 包当成正式版发给用户。
     */
    fun parseManifest(
        json: JSONObject,
        expectedChannel: String,
    ): Result? {
        val versionCode = json.optInt("versionCode", 0)
        val apkUrl = json.optString("apkUrl").trim()
        if (versionCode <= 0 || apkUrl.isEmpty()) return null
        // 防御纵深（OCR r1 medium）：apkUrl 才是真正被下载/安装的地址，信任面不能只
        // 覆盖清单 URL——清单一旦被误发或篡改，非官方域的 apkUrl 会直通下载路径。
        // CI 写入的形态固定是官方 Release 下载地址，这里要求 apkUrl 与清单同一
        // 可信域（https + 官方域名），非 GitHub 域（如钓鱼 host）一律丢弃。
        if (!UpdateTrust.trustedManifestUrl(apkUrl)) {
            AppLog.w(TAG, "清单 apkUrl 不在官方可信域，丢弃该清单：$apkUrl")
            return null
        }

        val declared = json.optString("channel")
        if (declared.isNotEmpty() && declared != expectedChannel) return null

        val tag = json.optString("tag")

        // 字段格式校验：畸形 size/sha256 会一路带进下载与安装校验，
        // 表现为「永远校验不过」或进度/空间判断异常，必须在解析层拦下。
        // optLong 会把非法值悄悄归一成 0，而 0 在下游等于「不校验长度」，
        // 正是这段校验要拦的失败形态；所以键存在就必须是可解析的非负数，
        // 否则整份清单丢弃。
        val sizeRaw = json.opt("size")
        val size: Long? =
            when {
                sizeRaw == null -> 0L

                // 键缺席：API 兜底清单没有 size，按未知处理
                sizeRaw is Number -> sizeRaw.toLong()

                sizeRaw is String -> sizeRaw.trim().toLongOrNull()

                else -> null // 显式 null / 嵌套对象等非法形态
            }
        if (size == null || size < 0) {
            AppLog.w(TAG, "清单 size 非法（$sizeRaw），丢弃该清单")
            return null
        }
        val rawSha = json.optString("sha256").trim().lowercase()
        val sha256: String?
        if (rawSha.isEmpty()) {
            // 没给哈希是 API 兜底的合法形态，下游会改用大小+包结构校验。
            sha256 = null
        } else {
            if (rawSha.length != 64 || rawSha.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                AppLog.w(TAG, "清单 sha256 不是 64 位十六进制，丢弃该清单")
                return null
            }
            sha256 = rawSha
        }

        return Result(
            ok = true,
            hasUpdate = false,
            versionCode = versionCode,
            versionName = json.optString("versionName").ifEmpty { tag.removePrefix("v") },
            channel = expectedChannel,
            tag = tag,
            notes = json.optString("notes").trim(),
            apkUrl = apkUrl,
            apkSize = size,
            sha256 = sha256,
            publishedAt = json.optString("publishedAt"),
        )
    }

    /**
     * 取一份清单 JSON。
     *
     * OCR #819：信任策略收紧后清单只能来自官方域名，镜像候选永远过不了
     * trustedManifestUrl——rank 的 ping/测速对这条路径是纯开销，已整个去掉。
     * 这里只打官方 URL，仍在总时限内；镜像只用于搬 APK 大文件。
     * 判成功用「能解析成 JSONObject」而不是 HTTP 200：有些源对不存在的
     * 文件也返回 200，内容是一段 HTML 错误页。
     */
    private fun httpGet(
        ctx: Context,
        url: String,
        headers: Map<String, String>,
        net: MirrorScoreboard.Net,
        cancel: Downloader.Cancel? = null,
    ): JSONObject? {
        if (cancel?.isCancelled == true) throw java.util.concurrent.CancellationException("取清单已取消")
        if (!UpdateTrust.trustedManifestUrl(url)) {
            AppLog.w(TAG, "拒绝非官方清单源：$url")
            return null
        }
        val t0 = System.currentTimeMillis()
        val direct = fetchJson(url, headers, cancel)
        // 记账用镜像清单里的规范 id "github"：失败也记 FAILED，
        // 直连的持续劣化在记分板里可见。
        // OCR low #408：check() 的 ctx 本来就非空，去掉无效空判与包装。
        MirrorScoreboard.record(
            ctx,
            net,
            "github",
            if (direct != null) MirrorScoreboard.Outcome.VERIFIED else MirrorScoreboard.Outcome.FAILED,
            elapsedMs = System.currentTimeMillis() - t0,
        )
        if (direct != null) {
            AppLog.i(TAG, "清单取自官方直连")
            return direct
        }
        AppLog.w(TAG, "官方清单获取失败：$url")
        return null
    }

    /** 清单响应体的字符上限：正常清单几 KB，64K 字符已极宽裕；超限视为无效响应。 */
    internal const val MAX_MANIFEST_CHARS = 64 * 1024

    /**
     * 有上限的读取：最多读 [limit] 个字符，还有剩余就判超限返回 null。
     *
     * 实现已收进 [Downloader.readBounded]（#729），这里保留薄委托：
     * 清单侧的上限语义由既有单测钉着，不该因为搬实现而失去覆盖。
     */
    internal fun readBounded(
        reader: java.io.Reader,
        limit: Int,
    ): String? = Downloader.readBounded(reader, limit)

    /** 对单个 URL 取 JSON；内容不是合法 JSON 也视为失败（镜像的错误页是 HTML）。 */
    private fun fetchJson(
        fullUrl: String,
        headers: Map<String, String>,
        cancel: Downloader.Cancel? = null,
    ): JSONObject? {
        // 连接、超时、状态码分类与有上限读取都走统一引擎（#729），
        // 这里只保留「必须是合法 JSON」这条业务判定与 NO_PROXY、8s/12s 的清单专用参数。
        val res =
            Downloader.fetchText(
                Downloader.Request(
                    url = fullUrl,
                    headers = headers,
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 12_000,
                    proxy = java.net.Proxy.NO_PROXY,
                ),
                maxChars = MAX_MANIFEST_CHARS,
                cancel = cancel,
            )
        if (res.kind == DownloadOutcome.Kind.CANCELLED) {
            // 取消必须向上传播：吞掉它会让镜像循环在协程取消后继续跑。
            throw java.util.concurrent.CancellationException("取清单已取消")
        }
        val text = res.text
        if (!res.ok || text == null) {
            AppLog.w(TAG, "取清单失败 $fullUrl：${res.kind} ${res.detail}")
            return null
        }
        // 镜像返回的 HTML 错误页同样会走到这里，JSONObject 会抛异常。
        return runCatching { JSONObject(text) }.getOrNull()
    }
}
