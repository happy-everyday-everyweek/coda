package com.coda.mobileui.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 个人供应商存储：读写 `zcode-data/.zcode/v2/provider_config.json`（schemaVersion:1 规则格式）。
 * 核心进程读取该文件生成模型注册表。
 */
object ProviderStore {
    enum class ProviderKind {
        /** 语言模型（对话/补全），走内核原有通路。 */
        LLM,

        /** 语音转文字，只用于把录音转成文本。 */
        ASR,
    }

    enum class ProviderOrigin {
        /** 用户手填端点与密钥。 */
        MANUAL,

        /** 通过 OAuth 授权添加，凭据在网关侧。 */
        OAUTH,

        /** App 自带的实现（如豆包网页匿名反代），不需要端点与密钥。 */
        BUILTIN,
    }

    data class Provider(
        var id: String,
        var name: String,
        var apiType: String,
        var baseUrl: String,
        var apiKey: String,
        var models: MutableList<String>,
        /**
         * 该供应商模型的上下文窗口（token）。
         *
         * 内核的模型配置是必填项；统一写 200000 会让 128k 模型被塞进过量上下文，
         * 上游直接报 context length exceeded。允许按供应商调整，默认仍是 200000。
         */
        var contextWindow: Int = 200000,
        /** 该供应商模型是否接受图片输入。 */
        var supportsImage: Boolean = true,
        /** 是否接受视频输入。多数聊天端点不支持，默认关。 */
        var supportsVideo: Boolean = false,
        /** 是否接受音频输入。 */
        var supportsAudio: Boolean = false,
        /** 是否接受 PDF 输入。 */
        var supportsPdf: Boolean = true,
        /** 模型是否支持工具调用；不支持时内核不应注入工具定义。 */
        var supportsToolCall: Boolean = true,
        /** 这条供应商属于哪类模型。老配置缺这两个字段时按 LLM + MANUAL 处理。 */
        var kind: ProviderKind = ProviderKind.LLM,
        /** 这条供应商是怎么加进来的。OAuth 的要在列表里能回到它自己的管理页。 */
        var origin: ProviderOrigin = ProviderOrigin.MANUAL,
    ) {
        /** 是否 OAuth 添加且对应平台仍在注册表里。 */
        val isOAuthManaged: Boolean
            get() = origin == ProviderOrigin.OAUTH && OAuthProviders.all.any { it.id == id }
    }

    fun fileFor(ctx: Context): File {
        val base = File(ctx.filesDir, "zcode-data/.zcode/v2")
        base.mkdirs()
        return File(base, "provider_config.json")
    }

    /** 172.16.0.0/12 私网段（172.16-31.x）前缀；只用来给缺协议的局域网地址补 http://。 */
    private val LAN_172 = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.")

    /**
     * 把用户填的端点规范化成「版本根」。
     *
     * 内核会在 baseUrl 后面自己拼 `/chat/completions`、`/models` 等路径。
     * 用户按文档习惯把整条接口地址贴进来是很常见的，不处理就会拼成
     * `.../v1/chat/completions/chat/completions`，请求 404，而界面上端点看起来完全正确。
     *
     * 只做保守裁剪：去掉尾部斜杠，以及已知的接口后缀；不动路径中间的部分。
     * [apiType] 用来处理协议差异：Anthropic 由内核自己补 `/v1`，端点留下 `/v1` 就会拼成
     * `.../v1/v1/messages`。
     */
    fun normalizeBaseUrl(
        raw: String,
        apiType: String = "",
    ): String {
        var v = raw.trim().trimEnd('/')
        // 本地/局域网网关最常见的写法是 `127.0.0.1:8317/v1`、`localhost:7864/v1`，
        // 或者 `192.168.1.5:8080/v1` 这类没写协议的地址。内核按 URL 校验 baseUrl，
        // 缺 http:// 会让整条供应商在注册阶段被跳过（界面只表现为模型列表为空）。
        // 带方括号的 IPv6 字面量由 "[" 覆盖，裸写的回环地址 ::1 单独列出。
        if (v.isNotEmpty() &&
            !v.startsWith("http://") &&
            !v.startsWith("https://") &&
            (
                v.startsWith("127.") ||
                    v.startsWith("localhost") ||
                    v.startsWith("0.0.0.0") ||
                    v.startsWith("[") ||
                    v.startsWith("10.") ||
                    v.startsWith("192.168.") ||
                    v.startsWith("::1") ||
                    LAN_172.containsMatchIn(v)
            )
        ) {
            v = "http://$v"
        }
        val suffixes =
            listOf(
                "/chat/completions",
                "/completions",
                "/responses",
                "/messages",
                "/models",
                "/audio/transcriptions",
            )
        var changed = true
        while (changed) {
            changed = false
            for (s in suffixes) {
                if (v.endsWith(s)) {
                    v = v.removeSuffix(s).trimEnd('/')
                    changed = true
                }
            }
        }
        // OpenAI 官方端点的版本根是 /v1；用户常只填 https://api.openai.com，
        // 也可能贴整条 https://api.openai.com/chat/completions。这一步必须放在
        // 后缀裁剪之后：先补 /v1 再裁剪会把 /chat/completions 剪掉、留下没有 /v1
        // 的裸域名，内核再拼 /chat/completions 就打到错误地址。
        // Anthropic 不能套这条规则：内核自己会给它补 /v1。
        if (v == "https://api.openai.com" || v == "http://api.openai.com") {
            v += "/v1"
        }
        // Anthropic 的版本段由内核补：这里再留一层 /v1，最终就是 /v1/v1/messages。
        if (apiType.startsWith("anthropic")) {
            while (v.endsWith("/v1")) {
                v = v.removeSuffix("/v1").trimEnd('/')
            }
        }
        return v
    }

    /**
     * 读取也要持写锁（OCR r6 high）：损坏标志由 load 重置/置位，
     * 不持锁的 load（Bg 预热、OAuth 刷新）与 update 并发时，会把
     * update 刚置位的 mainCorrupt 重置掉，损坏保护被绕过。
     * 锁可重入，update/save 内部再调 load 不死锁。
     */
    fun load(ctx: Context): MutableList<Provider> {
        // 热路径免锁（OCR r7 medium）：UI 线程频繁 load，写锁被后台 OAuth
        // 刷新/迁移按住整个磁盘 I/O 时会把主线程卡到 ANR。三份文件的
        // (存在, mtime, size) 签名没变且上次读取无损坏时，直接回缓存深拷贝。
        // 签名变了或处于损坏保护（需要每轮重试让用户修复生效）才走慢路径。
        val sig = diskSignature(ctx)
        val cached = readCache
        if (cached != null && cached.signature == sig && !anyCorrupt()) {
            return deepCopy(cached.providers)
        }
        synchronized(writeLock) {
            // 双检：等锁期间别的线程可能刚刷新过缓存。
            val inner = readCache
            val sigNow = diskSignature(ctx)
            if (inner != null && inner.signature == sigNow && !anyCorrupt()) {
                return deepCopy(inner.providers)
            }
            val loaded = loadLocked(ctx)
            // 签名必须在读取前后一致才可缓存（OCR r9 high）：DataBackup.restore
            // 与内核不持 writeLock 直接写文件，读取与取签名之间被改写时，
            // 旧内容会挂在新签名下，之后每次快路径都返回陈旧数据。
            // 损坏时同样不建缓存：下一轮 load 必须重新读盘，用户修复才能被看见。
            val sigAfter = diskSignature(ctx)
            if (!anyCorrupt() && sigAfter == sigNow) {
                readCache = ReadCache(sigAfter, deepCopy(loaded))
            } else {
                readCache = null
            }
            return loaded
        }
    }

    private class ReadCache(
        val signature: String,
        val providers: MutableList<Provider>,
    )

    @Volatile
    private var readCache: ReadCache? = null

    /**
     * 外部写者作废旧缓存（OCR r9 medium）：DataBackup.restore 等不持
     * writeLock 直接写这三份文件，同 mtime tick 内等长重写时签名不变，
     * 快路径会继续端出写前数据。绕过本类写盘的路径完成后必须调用这里。
     */
    /**
     * 外部写者（DataBackup.restore）必须在这把锁内写这三份文件（OCR r11）：
     * 只做事后 invalidate 仍会被「读旧内容→写盘→sigAfter==sigNow」的在途
     * load 重新钉回旧缓存。锁与 load/save 同一把，写期间读方进不来。
     */
    fun <T> withWriteLock(block: () -> T): T = synchronized(writeLock) { block() }

    fun invalidateReadCache() {
        // 持写锁清（OCR r11）：无锁清会被在途 load 的「sigAfter==sigNow」
        // 重新钉回旧缓存——同 mtime tick 等长重写正是这个钩子要防的场景。
        synchronized(writeLock) { readCache = null }
    }

    /** 三份文件的 (存在, mtime, size) 签名；任一变化都让缓存失效。 */
    private fun diskSignature(ctx: Context): String {
        val sb = StringBuilder()
        for (f in listOf(fileFor(ctx), asrFile(ctx), metaFile(ctx))) {
            sb.append(f.exists()).append(':').append(f.lastModified()).append(':').append(f.length()).append('|')
        }
        return sb.toString()
    }

    /** 深拷贝：Provider 全是 var，调用方会就地改字段，缓存不能被共享引用污染。 */
    private fun deepCopy(list: List<Provider>): MutableList<Provider> =
        list.map { it.copy(models = it.models.toMutableList()) }.toMutableList()

    private fun loadLocked(ctx: Context): MutableList<Provider> {
        // 每轮读取重新判定：用户修好或删掉损坏文件后，迁移逻辑应该恢复工作。
        sidecarCorrupt = false
        mainCorrupt = false
        val f = fileFor(ctx)
        var legacyMarker = false
        // 主文件解析失败时只读降级：任何自动迁移都不能把一份还能手工抢救的配置换成空内容。
        var corrupt = false
        val parsed =
            if (!f.exists()) {
                mutableListOf()
            } else {
                val text = runCatching { f.readText() }.getOrNull()
                if (text == null) {
                    corrupt = true
                    backupCorrupt(f)
                    AppLog.w("ProviderStore", "读取 ${f.name} 失败，已备份原件并跳过自动迁移")
                    mutableListOf()
                } else {
                    try {
                        // 先解析成功再判断旧字段：解析失败时若把 marker 置真，
                        // 下面的「重写干净格式」会把一份坏掉但可能可救的配置直接清空。
                        val root = JSONObject(text)
                        // 结构校验（OCR r1 high）：语法合法但结构不认识的文件不能被
                        // 当成「没有供应商」，否则之后的 update/save 会把它覆盖成空。
                        // 抛异常走下面的损坏分支：备份原件并拒绝写盘。
                        requireProviderConfigSchema(root)
                        val list = parse(root)
                        legacyMarker = text.contains("codaKind") || text.contains("codaOrigin")
                        list
                    } catch (t: Throwable) {
                        corrupt = true
                        backupCorrupt(f)
                        AppLog.w("ProviderStore", "解析 ${f.name} 失败：${t.message ?: t.javaClass.simpleName}，已备份原件")
                        mutableListOf()
                    }
                }
            }
        // ASR 供应商单独存：它们不该进内核的供应商文件，否则 whisper 这类
        // 转写模型会被当成聊天模型注册进模型选择器。
        val combined = parsed.toMutableList()
        for (asr in readAsr(ctx)) {
            if (combined.none { it.id == asr.id }) combined += asr
        }
        applyMeta(ctx, combined)
        // 旧配置里已保存的端点/密钥也要修（见 repairProviders）：用户当初可能贴了
        // 完整的 `/v1/chat/completions`，或者本地地址没写 http://，或者密钥留空。
        // 这些条目在内核里会被跳过；只修新输入的代码救不了已经存在的配置。
        val repaired = repairProviders(combined)
        // 旧 meta 没有多模态字段。缺这几个键时也要重写一次，否则内核里仍是
        // supportsImage=false 的旧模型规则，升级后视觉模型依旧收不到图片。
        val metaHasCapabilities = runCatching { metaFile(ctx).readText() }.getOrDefault("").contains("supportsImage")
        // 旧版本把 ASR 也写在内核文件里；检测到就迁移到独立文件，
        // 否则内核仍会把 whisper 这类模型注册进聊天模型列表。
        val kernelHasAsr = parsed.any { it.kind == ProviderKind.ASR }
        // 任何一份文件坏掉都不做自动迁移：内存里此时只有「能解析出来的那部分」，
        // 照常 save() 会把损坏文件连同旁路数据一起覆盖成空。
        if (corrupt || sidecarCorrupt) {
            mainCorrupt = corrupt
            AppLog.w("ProviderStore", "供应商配置或其旁路文件解析失败，本次跳过自动迁移，保留磁盘原文件")
            return mergeBuiltins(combined)
        }
        if (legacyMarker || kernelHasAsr || repaired || (combined.any { it.kind == ProviderKind.LLM } && !metaHasCapabilities)) {
            AppLog.i("ProviderStore", "迁移旧供应商配置：清理 Coda 字段、修端点并把 ASR 移出内核文件")
            // 已在写锁内且刚确认无损坏：直接 saveLocked，不再经 save 重复 load。
            saveLocked(ctx, combined)
        }
        return mergeBuiltins(combined)
    }

    /**
     * 就地修复旧配置里的端点、密钥与协议名，返回是否有改动。
     *
     * 也要给 [save] 复用：save 为了拿损坏状态会先 load 一次，那次 load 可能刚把
     * 磁盘上的旧配置修好并落盘，而调用方手里的列表是修复前的副本；直接写盘
     * 会把刚完成的迁移覆盖回去。写盘前对同一批规则再跑一遍，两边结果一致。
     */
    private fun repairProviders(list: List<Provider>): Boolean {
        var repaired = false
        for (p in list) {
            val normalized = normalizeBaseUrl(p.baseUrl, p.apiType)
            if (normalized != p.baseUrl) {
                p.baseUrl = normalized
                repaired = true
            }
            if (p.kind == ProviderKind.LLM && p.apiKey.isBlank()) {
                p.apiKey = "coda-no-key"
                repaired = true
            }
            // 旧版 UI 把 Anthropic 类型写成 "anthropic"，而内核枚举只认
            // "anthropic-messages"。这个非法值会让内核整份配置解析失败，
            // 已保存的用户必须在这里就地修正。
            if (p.apiType == "anthropic") {
                p.apiType = "anthropic-messages"
                repaired = true
            }
        }
        return repaired
    }

    // ------------------------------------------------------------ Coda 侧元数据
    //
    // 内核用 `.strict()` schema 解析这份文件，provider 规则里只允许
    // providerId/templateId/providerName/enabled/config。早先把 codaKind 与 codaOrigin
    // 直接写进规则，多出的键会让整份配置解析失败——内核读到的是「没有供应商」，
    // 表现就是核心在跑但模型列表全空。
    //
    // 所以 Coda 自己的分类写到旁路文件，内核文件保持纯净。内核重写主文件时这里不受影响。

    private const val META_FILE = "coda-provider-meta.json"

    private fun metaFile(ctx: Context): File = File(fileFor(ctx).parentFile, META_FILE)

    /** 备份与诊断需要拿到旁路文件的位置；内核只认 provider_config.json。 */
    fun metaFileFor(ctx: Context): File = metaFile(ctx)

    /**
     * 旁路文件（ASR / meta）出现过解析失败。
     *
     * [load] 看到它就不再执行自动迁移：此时内存里只有能解析的那部分，
     * 照常重写会把损坏但可能可救的文件换成空内容。
     */
    @Volatile
    private var sidecarCorrupt = false

    /**
     * 主文件（provider_config.json）本轮 load 是否解析失败（#770）。
     *
     * 之前只是 load 的局部变量，update 看不到：load 因损坏跳过迁移返回部分列表，
     * update 却无条件 save，把损坏但可救的文件覆盖成空——.corrupt 备份成了唯一副本。
     */
    @Volatile
    private var mainCorrupt = false

    /** 本轮 load 后是否有任一文件处于损坏状态；update 据此拒绝写盘。 */
    internal fun anyCorrupt(): Boolean = mainCorrupt || sidecarCorrupt

    /**
     * 损坏保护判定（#770 的可测内核）：任一文件损坏时 update 不得执行 block、
     * 不得写盘，返回 false。load 返回的部分列表只够展示，不够落盘。
     */
    internal fun updateAllowed(
        mainCorrupt: Boolean,
        sidecarCorrupt: Boolean,
    ): Boolean = !mainCorrupt && !sidecarCorrupt

    /** 把解析失败的文件留一份原件；已有备份时不覆盖最早那份。 */
    private fun backupCorrupt(f: File) {
        runCatching {
            val backup = File(f.parentFile, f.name + ".corrupt")
            if (f.isFile && !backup.exists()) {
                f.copyTo(backup, overwrite = false)
                AppLog.w("ProviderStore", "已备份损坏的 ${f.name} → ${backup.name}")
            }
        }.onFailure {
            AppLog.w("ProviderStore", "备份 ${f.name} 失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    /** 读一份旁路 JSON；解析失败时备份、记日志并置位 [sidecarCorrupt]。 */
    private fun readJsonObject(f: File): JSONObject? {
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText())
        } catch (t: Throwable) {
            invalidSidecar(f, t.message ?: t.javaClass.simpleName)
            null
        }
    }

    /**
     * 旁路文件结构校验失败（OCR r1 high）：语法合法但缺少约定的 `providers`
     * 容器时，读出来是空表，和「没有数据」不可区分；放过去的下一次 update/save
     * 会把用户的原件覆盖成空。按解析失败同等处理：备份原件、置位损坏、拒绝写盘。
     */
    private fun invalidSidecar(
        f: File,
        reason: String,
    ) {
        sidecarCorrupt = true
        backupCorrupt(f)
        AppLog.w("ProviderStore", "解析 ${f.name} 失败：$reason，已备份原件")
    }

    /** 旁路元数据：内核不认识的字段都放这里。 */
    private data class Meta(
        val kind: ProviderKind,
        val origin: ProviderOrigin,
        val contextWindow: Int,
        val supportsImage: Boolean,
        val supportsVideo: Boolean,
        val supportsAudio: Boolean,
        val supportsPdf: Boolean,
        val supportsToolCall: Boolean,
    )

    private fun readMeta(ctx: Context): Map<String, Meta> {
        val f = metaFile(ctx)
        val root = readJsonObject(f) ?: return emptyMap()
        // 结构校验（OCR r1 high）：语法合法但缺少 `providers` 对象时，空表会和
        // 「没有元数据」不可区分；直接放行的话，后续 writeMeta 会把用户原件覆盖成空。
        val items = root.optJSONObject("providers")
        if (items == null) {
            invalidSidecar(f, "缺少 providers 对象")
            return emptyMap()
        }
        return runCatching {
            val out = mutableMapOf<String, Meta>()
            val keys = items.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = items.optJSONObject(id) ?: continue
                val kind = if (o.optString("kind") == "asr") ProviderKind.ASR else ProviderKind.LLM
                val origin =
                    when (o.optString("origin")) {
                        "oauth" -> ProviderOrigin.OAUTH
                        "builtin" -> ProviderOrigin.BUILTIN
                        else -> ProviderOrigin.MANUAL
                    }
                out[id] =
                    Meta(
                        kind = kind,
                        origin = origin,
                        contextWindow = o.optInt("contextWindow", 200000).coerceAtLeast(1),
                        supportsImage = o.optBoolean("supportsImage", true),
                        supportsVideo = o.optBoolean("supportsVideo", false),
                        supportsAudio = o.optBoolean("supportsAudio", false),
                        supportsPdf = o.optBoolean("supportsPdf", true),
                        supportsToolCall = o.optBoolean("supportsToolCall", true),
                    )
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun writeMeta(
        ctx: Context,
        providers: List<Provider>,
    ): Boolean {
        val root = JSONObject()
        val items = JSONObject()
        for (p in providers) {
            if (isBuiltin(p)) continue
            items.put(
                p.id,
                JSONObject()
                    .put("kind", if (p.kind == ProviderKind.ASR) "asr" else "llm")
                    .put(
                        "origin",
                        when (p.origin) {
                            ProviderOrigin.OAUTH -> "oauth"
                            ProviderOrigin.BUILTIN -> "builtin"
                            else -> "manual"
                        },
                    ).put("contextWindow", p.contextWindow)
                    .put("supportsImage", p.supportsImage)
                    .put("supportsVideo", p.supportsVideo)
                    .put("supportsAudio", p.supportsAudio)
                    .put("supportsPdf", p.supportsPdf)
                    .put("supportsToolCall", p.supportsToolCall),
            )
        }
        root.put("providers", items)
        return writeTextAtomic(metaFile(ctx), root.toString(2))
    }

    private fun applyMeta(
        ctx: Context,
        providers: MutableList<Provider>,
    ) {
        val meta = readMeta(ctx)
        if (meta.isEmpty()) return
        for (p in providers) {
            val m = meta[p.id] ?: continue
            p.kind = m.kind
            p.origin = m.origin
            p.contextWindow = m.contextWindow
            p.supportsImage = m.supportsImage
            p.supportsVideo = m.supportsVideo
            p.supportsAudio = m.supportsAudio
            p.supportsPdf = m.supportsPdf
            p.supportsToolCall = m.supportsToolCall
        }
    }

    // ------------------------------------------------------------ ASR 供应商
    //
    // 内核的供应商文件只该有语言模型。ASR 供应商（whisper 之类）走的是
    // AsrClient 自己的转写请求，内核既不认识也不该把它们注册成聊天模型；
    // 早先混写在一起时，转写模型会出现在模型选择器里，选中后发聊天请求必然失败。

    private const val ASR_FILE = "coda-asr-providers.json"

    private fun asrFile(ctx: Context): File = File(fileFor(ctx).parentFile, ASR_FILE)

    /** 备份需要单独取这份文件：ASR 供应商不在内核配置里。 */
    fun asrFileFor(ctx: Context): File = asrFile(ctx)

    private fun readAsr(ctx: Context): List<Provider> {
        val f = asrFile(ctx)
        val root = readJsonObject(f) ?: return emptyList()
        // 结构校验（OCR r1 high）：语法合法但缺少 `providers` 数组时，空表会和
        // 「没有 ASR 供应商」不可区分；放行的话，后续 writeAsr 会把原件覆盖成空。
        val arr = root.optJSONArray("providers")
        if (arr == null) {
            invalidSidecar(f, "缺少 providers 数组")
            return emptyList()
        }
        return runCatching {
            val out = mutableListOf<Provider>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                val models = mutableListOf<String>()
                o.optJSONArray("models")?.let { a ->
                    for (j in 0 until a.length()) {
                        val m = a.optString(j)
                        if (m.isNotEmpty()) models += m
                    }
                }
                out +=
                    Provider(
                        id = id,
                        name = o.optString("name").ifEmpty { id },
                        apiType = o.optString("apiType").ifEmpty { "openai-chat-completions" },
                        baseUrl = o.optString("baseUrl"),
                        apiKey = o.optString("apiKey"),
                        models = models,
                        kind = ProviderKind.ASR,
                        origin = ProviderOrigin.MANUAL,
                    )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeAsr(
        ctx: Context,
        providers: List<Provider>,
    ): Boolean {
        val arr = JSONArray()
        for (p in providers) {
            val modelArray = JSONArray()
            p.models.forEach { modelArray.put(it) }
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("apiType", p.apiType)
                    .put("baseUrl", p.baseUrl)
                    .put("apiKey", p.apiKey)
                    .put("models", modelArray),
            )
        }
        return writeTextAtomic(asrFile(ctx), JSONObject().put("providers", arr).toString(2))
    }

    /**
     * 所有写入共用一把锁：save / writeAsr / writeMeta 可能由 UI 线程与迁移逻辑同时触发，
     * 只保证单个文件原子替换还不够，三份文件的先后顺序也不能交错。
     */
    private val writeLock = Any()

    /**
     * 供备份恢复使用的原子写入口（OCR r12）：复用临时文件+改名路径，
     * 调用方（DataBackup）已持 withWriteLock，synchronized 可重入。
     */
    internal fun writeRestoredAtomic(
        target: File,
        text: String,
    ): Boolean = writeTextAtomic(target, text)

    /**
     * 先写临时文件再改名：内核可能正在读同一份配置，不能让它看到半截 JSON。
     *
     * 临时名带纳秒后缀：多个写入者共用 `<name>.tmp` 时，一个线程会把另一个线程
     * 尚未写完的内容 rename 上线，正好产生本方法要避免的半截文件。
     */
    private fun writeTextAtomic(
        target: File,
        text: String,
    ): Boolean =
        synchronized(writeLock) {
            runCatching {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, target.name + "." + System.nanoTime() + ".tmp")
                try {
                    tmp.writeText(text)
                    // 失败时不回退成 writeText(target)：那会在目标文件上留下半截 JSON。
                    if (!tmp.renameTo(target)) throw IllegalStateException("替换 ${target.name} 失败")
                    true
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
            }.onFailure {
                AppLog.w("ProviderStore", "写 ${target.name} 失败：${it.message ?: it.javaClass.simpleName}")
            }.getOrDefault(false)
        }

    // ------------------------------------------------------------ 内置供应商

    /**
     * 内置豆包语音（网页匿名反代）的 provider id。
     *
     * 它不是真实端点：baseUrl 写的是内部标记，转写时走 [DoubaoAsr] 而不是 HTTP。
     * 这样它在设置页里长得跟其他 ASR 供应商一样，可以点进去测、可以看状态，
     * 但不需要用户填任何东西——开箱即用。
     */
    const val BUILTIN_DOUBAO_ASR = "coda_doubao_web"

    /** `baseUrl` 的内部标记，用来在转写分发时认出内置 provider。 */
    const val BUILTIN_DOUBAO_SCHEME = "coda-doubao-web://anonymous"

    /** 定义所有内置 provider（当前只有一个，后续可加）。 */
    fun builtins(): List<Provider> =
        listOf(
            Provider(
                id = BUILTIN_DOUBAO_ASR,
                name = "豆包语音（内置）",
                apiType = "doubao-web-anonymous",
                baseUrl = BUILTIN_DOUBAO_SCHEME,
                apiKey = "",
                models = mutableListOf("doubao-voice"),
                kind = ProviderKind.ASR,
                origin = ProviderOrigin.BUILTIN,
            ),
        )

    /** 这条 provider 是不是内置的（不需要端点、不需要密钥）。 */
    fun isBuiltin(p: Provider): Boolean = p.id == BUILTIN_DOUBAO_ASR || p.origin == ProviderOrigin.BUILTIN

    /**
     * 把内置 provider 并进读取结果。
     *
     * 只在内存里合并，不落盘：用户配置文件里永远没有它，卸载重装或改内置定义
     * 都自然生效，也不会因为版本升级留下过期条目。用户自己删不掉它（删了下次
     * 读取又会补回来），这符合「自带、默认接入」的要求。
     */
    private fun mergeBuiltins(parsed: MutableList<Provider>): MutableList<Provider> {
        val out = parsed.toMutableList()
        for (b in builtins()) {
            if (out.none { it.id == b.id }) out.add(0, b)
        }
        return out
    }

    private const val ACCOUNT_PREFIX = "account:"

    private fun JSONObject.isAccountRule(): Boolean = optString("providerId").startsWith(ACCOUNT_PREFIX)

    fun parse(root: JSONObject): MutableList<Provider> {
        val out = mutableListOf<Provider>()
        val rules =
            root
                .optJSONObject("config")
                ?.optJSONObject("providerConfigRules")
                ?.optJSONArray("providerRules") ?: return out
        for (i in 0 until rules.length()) {
            val r = rules.optJSONObject(i) ?: continue
            // 固定账号是内核内置供应商的稀疏覆盖，不是可由 Android 编辑的 API Key 供应商。
            // 不投影成 Provider，否则缺省的 access 和旁路元数据都会触发错误的旧版迁移。
            if (r.isAccountRule()) continue
            val cfg = r.optJSONObject("config") ?: continue
            val api = cfg.optJSONObject("api")
            val models = mutableListOf<String>()
            cfg.optJSONArray("personalModelIds")?.let { a ->
                // 过滤空条目（与 readAsr 一致）：空 modelId 会生成不可用的内核规则。
                for (j in 0 until a.length()) {
                    val m = a.optString(j)
                    if (m.isNotEmpty()) models += m
                }
            }
            out +=
                Provider(
                    id = r.optString("providerId"),
                    // 内核的稀疏字段可以缺省或显式为 null。optString 会把它们转为空串或字面量
                    // “null”，写回 api.type 时会使整个配置不再符合内核的枚举约束。
                    name = (r.opt("providerName") as? String).orEmpty().ifEmpty { r.optString("providerId") },
                    apiType = (api?.opt("type") as? String) ?: "openai-chat-completions",
                    baseUrl = (api?.opt("baseUrl") as? String).orEmpty(),
                    apiKey = (cfg.optJSONObject("access")?.opt("apiKey") as? String).orEmpty(),
                    models = models,
                    // 老配置文件没有这两个字段：默认语言模型 + 手动添加，
                    // 保证升级后既有供应商表现不变。
                    kind =
                        when (r.optString("codaKind")) {
                            "asr" -> ProviderKind.ASR
                            else -> ProviderKind.LLM
                        },
                    // 来源可以从 id 反推：OAuth 供应商的 id 与注册表里的平台 id 一一对应
                    // （OAuthLogin 落库时就是这么写的）。这样即使字段缺失也能正确识别。
                    origin =
                        when {
                            r.optString("codaOrigin") == "oauth" -> ProviderOrigin.OAUTH
                            OAuthProviders.all.any { it.id == r.optString("providerId") } -> ProviderOrigin.OAUTH
                            else -> ProviderOrigin.MANUAL
                        },
                )
        }
        return out
    }

    /** 恢复预检必须是纯解析：load 会对损坏文件降级、备份，甚至自动迁移，不能用于判成功。 */
    internal fun validateRestore(entry: String, root: JSONObject) {
        when (entry) {
            BackupCategory.ENTRY_PROVIDER_CONFIG -> ProviderRestoreSchema.validate(root)
            BackupCategory.ENTRY_PROVIDER_META -> {
                val providers = root.optJSONObject("providers") ?: error("供应商元信息缺少 providers 对象")
                check(providers.keys().asSequence().all { providers.optJSONObject(it) != null }) { "供应商元信息格式错误" }
            }
            BackupCategory.ENTRY_ASR_PROVIDERS -> {
                val providers = root.optJSONArray("providers") ?: error("转写供应商缺少 providers 数组")
                for (i in 0 until providers.length()) {
                    val id = providers.optJSONObject(i)?.opt("id")
                    check(id is String && id.isNotEmpty()) { "转写供应商格式错误" }
                }
            }
            else -> error("未知供应商文件")
        }
    }

    /**
     * 主文件结构校验（OCR r1 high）。
     *
     * [parse] 只对语法错误报错：结构是合法的 JSON、但缺 `config`、缺
     * `providerConfigRules`、缺 `providerRules` 数组，或 `schemaVersion` 不是
     * 当前支持的 1 时，它会静默返回空列表，调用方分不清「没有供应商」和「配置
     * 不认识」。后者一旦放行，随后的 update/save 会把用户的原件覆盖成空。
     * 内核的 strict schema 要求顶层 `schemaVersion:1`，`config` 里必须有
     * `providerConfigRules.providerRules`；结构不符一律抛异常，交给 loadLocked
     * 的 catch 按损坏处理（备份原件、拒绝写盘）。
     */
    private fun requireProviderConfigSchema(root: JSONObject) {
        if (root.optInt("schemaVersion", -1) != 1) {
            throw IllegalStateException("schemaVersion 不是当前支持的 1")
        }
        val config = root.optJSONObject("config") ?: throw IllegalStateException("缺少 config 对象")
        val rules =
            config.optJSONObject("providerConfigRules")
                ?: throw IllegalStateException("缺少 config.providerConfigRules 对象")
        if (rules.optJSONArray("providerRules") == null) {
            throw IllegalStateException("缺少 config.providerConfigRules.providerRules 数组")
        }
    }

    /**
     * 输出 token 上限：受模型上下文窗口约束。
     * 小窗口（8k/16k）留一半给输入；大窗口封顶 32768，保持既有行为。
     * 窗口非法（<=0）时按最小 1 处理，避免生成 max=0 的死规则。
     */
    internal fun outputTokenCap(contextWindow: Int): Int {
        val window = contextWindow.coerceAtLeast(1)
        return minOf(32768, window / 2).coerceAtLeast(1)
    }

    /** 把一条供应商合并进列表：同 id 替换，不同 id 追加。 */
    fun upsert(
        list: MutableList<Provider>,
        incoming: Provider,
    ) {
        list.removeAll { it.id == incoming.id }
        list += incoming
    }

    /**
     * 在写锁内完成「读-改-写」。
     *
     * OAuth 授权落库、设置页编辑、旧配置迁移都会调用 save，各自先 load 再 save 的话，
     * 两次并发保存里后写的那次会把前一次的改动整条覆盖掉。锁必须在读之前拿。
     */
    fun update(
        ctx: Context,
        block: (MutableList<Provider>) -> Unit,
    ): Boolean =
        synchronized(writeLock) {
            val list = load(ctx)
            // 任一文件损坏时拒绝写盘（#770）：load 返回的是部分解析结果，
            // 无条件 save 会把损坏但可救的文件覆盖成空，.corrupt 备份成唯一副本。
            if (anyCorrupt()) {
                AppLog.w("ProviderStore", "配置处于损坏保护状态，本次更新不落盘")
                return@synchronized false
            }
            block(list)
            // 锁自 load 起连续持有，损坏状态不会被别的写者改变：
            // 直接 saveLocked，不再经 save 重复 load 三个文件（OCR r7 medium）。
            saveLocked(ctx, list)
        }

    /**
     * 落盘。锁用 [writeLock] 而不是实例监视器（#804）：
     * update 持 writeLock 再进 @Synchronized save，而直接调 save 的线程
     * 先拿实例监视器再在 writeTextAtomic 里等 writeLock——两把锁相反顺序，
     * OAuth 后台线程与 UI 线程并发时经典死锁。统一成一把可重入锁。
     */
    fun save(
        ctx: Context,
        providers: List<Provider>,
    ): Boolean =
        synchronized(writeLock) {
            // 直接 load→改→save 的路径也要过损坏保护（OCR r6 high）：
            // 设置页的添加/编辑/删除表单不走 update，只护 update 等于没护。
            // 在锁内重新 load 一次拿最新损坏状态：调用方可能在锁外 load 过，
            // 那份状态可能被并发的另一次 load 重置（见下）。
            load(ctx)
            if (anyCorrupt()) {
                AppLog.w("ProviderStore", "配置处于损坏保护状态，save 拒绝落盘")
                return@synchronized false
            }
            // 上面这次 load 可能刚把磁盘上的旧配置修好（端点归一化、空密钥占位、
            // 旧 Anthropic 类型名），而 providers 是调用方手里的副本：直接写会
            // 把刚完成的迁移覆盖回旧值（OCR r1 high）。落盘前对同一批规则
            // 再修一遍。注意 save 的语义是整表替换，调用方列表若早于别处完成的
            // 一次保存，仍会覆盖那次改动；需要读-改-写的调用方应走 update。
            repairProviders(providers)
            saveLocked(ctx, providers)
        }

    private fun JSONObject?.rules(key: String): List<JSONObject> {
        val array = this?.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    // Provider 只是 Android 可编辑字段的投影。网关对账也会走写回路径，不能用这份
    // 投影重建账号覆盖、默认选型和手动模型；只清除明确删除的普通供应商所关联的配置。
    private fun encodeConfig(
        previous: JSONObject,
        persist: List<Provider>,
    ): JSONObject {
        val config = JSONObject()
        val rules = previous.optJSONObject("providerConfigRules").rules("providerRules")
        val (accounts, editable) = rules.partition { it.isAccountRule() }
        val previousById = editable.associateBy { it.getString("providerId") }
        val removed = previousById.keys - persist.map { it.id }
        val order = linkedSetOf<String>()
        previous.optJSONArray("providerOrder")?.let { old ->
            for (i in 0 until old.length()) {
                val id = old.getString(i)
                if (id !in removed) order.add(id)
            }
        }
        persist.forEach { order.add(it.id) }
        config.put("providerOrder", JSONArray(order))
        previous.optJSONObject("defaultModelSelection")?.let { selection ->
            if (selection.getString("providerId") !in removed) config.put("defaultModelSelection", selection)
        }
        val prules = JSONArray(accounts)
        for (p in persist) {
            val r = JSONObject().put("providerId", p.id).put("providerName", p.name)
            previousById[p.id]?.let { old ->
                r.put("enabled", old.opt("enabled"))
                r.put("templateId", old.opt("templateId"))
            }
            // 这里不能写任何 Coda 扩展字段：内核的规则 schema 是 strict 的，
            // 多一个键就会让整份文件解析失败。分类信息写到旁路 meta（见 writeMeta）。
            val cfg = JSONObject()
            cfg.put("group", "standard-personal")
            cfg.put("access", JSONObject().put("type", "api-key").put("apiKey", p.apiKey))
            cfg.put("api", JSONObject().put("type", p.apiType).put("baseUrl", p.baseUrl))
            val mids = JSONArray()
            p.models.forEach { mids.put(it) }
            cfg.put("personalModelIds", mids)
            cfg.put("modelOrder", mids)
            r.put("config", cfg)
            prules.put(r)
        }
        config.put("providerConfigRules", JSONObject().put("providerRules", prules))

        val models = previous.optJSONObject("modelConfigRules")
        val manual = models.rules("manualProviderModelRules").filterNot { it.getString("providerId") in removed }
        val manualIds = manual.map { it.getString("providerId") to it.getString("modelId") }.toSet()
        val mrules = JSONArray(models.rules("providerModelRules").filter { it.isAccountRule() })
        // 只为真正落盘的供应商写模型规则：内置 provider 不写 providerRules，
        // 再给它写 modelConfigRules 就是悬空引用（schema 不拦，但内核注册不到）。
        // OCR low #381：persist 定义时已按 LLM 过滤，内层再 filter 恒真。
        for (p in persist) {
            for (m in p.models) {
                // 内核拒绝同一模型同时具有智能规则和手动规则，手动配置优先。
                if ((p.id to m) in manualIds) continue
                val r = JSONObject().put("providerId", p.id).put("modelId", m)
                val cfg = JSONObject()
                // 必须显式 true。内核的模型注册逻辑是 `modelEnabled = modelConfig.enabled === true`，
                // 缺省不是「按启用处理」，而是直接判为不可执行：供应商在、模型规则也在，
                // settings.model.available 却是空的，界面就表现为「拉不到模型列表」。
                cfg.put("enabled", true)
                // 内核按 complete schema 校验模型配置：properties 的八项与 optionSpecs
                // 的两项都必须齐全，缺一项就判为不可执行。之前只写 contextWindow，
                // 结果是「模型在列表里、却选不了/一发就报不可用」。
                val props = JSONObject()
                props.put("requiresMfjsToolSchema", false)
                props.put("contextWindow", p.contextWindow.coerceAtLeast(1))
                val inputFormat = JSONObject()
                inputFormat.put("supportsText", true)
                inputFormat.put("supportsImage", p.supportsImage)
                inputFormat.put("supportsVideo", p.supportsVideo)
                inputFormat.put("supportsAudio", p.supportsAudio)
                inputFormat.put("supportsPdf", p.supportsPdf)
                props.put("inputFormat", inputFormat)
                props.put("outputFormat", JSONObject().put("supportsText", true))
                props.put("supportsToolCall", p.supportsToolCall)
                props.put("supportsJsonSchemaOutput", false)
                props.put("supportsNativeWebSearch", false)
                props.put("supportsMidConversationSystem", false)
                cfg.put("properties", props)
                // 档位只声明中性的一档：手填模型的推理能力未知，不能像早先那样
                // 对所有模型都写 disabled/enabled 两级。
                val specs = JSONObject()
                val level = JSONObject()
                level.put("values", JSONArray().put("disabled"))
                level.put("map", "{}")
                specs.put("reasoningLevel", level)
                val limit = JSONObject()
                // 输出上限受上下文窗口约束：小窗口模型（8k/16k）不能声明 32k 输出预算，
                // 否则请求会超出模型窗口。留一半窗口给输入，32k 作为大窗口的封顶。
                limit.put("max", outputTokenCap(p.contextWindow))
                limit.put("map", "{}")
                specs.put("maxOutputTokens", limit)
                cfg.put("optionSpecs", specs)
                r.put("config", cfg)
                mrules.put(r)
            }
        }
        config.put(
            "modelConfigRules",
            JSONObject()
                .put("providerModelRules", mrules)
                .put("manualProviderModelRules", JSONArray(manual)),
        )
        return JSONObject().put("schemaVersion", 1).put("config", config)
    }

    private fun saveLocked(
        ctx: Context,
        providers: List<Provider>,
    ): Boolean {
        // 内置 provider 不落盘：它由 code 定义，写进配置会在升级后留下过期副本，
        // 也会让用户以为能改能删。这里统一过滤掉。
        val all = providers.filter { !isBuiltin(it) }
        // ASR 与 LLM 分家：ASR 不进内核文件，避免转写模型被注册成聊天模型。
        val asr = all.filter { it.kind == ProviderKind.ASR }
        val persist = all.filter { it.kind == ProviderKind.LLM }
        if (persist.any { it.id.startsWith(ACCOUNT_PREFIX) }) return false

        // 持写锁读取当前原件（不是 UI 或读缓存中的旧副本），读取或合并失败就不写旁路。
        val file = fileFor(ctx)
        val root =
            try {
                val previous = if (file.exists()) JSONObject(file.readText()).also(::requireProviderConfigSchema) else null
                encodeConfig(previous?.getJSONObject("config") ?: JSONObject(), persist)
            } catch (_: Exception) {
                AppLog.w("ProviderStore", "无法合并原供应商规则，取消写入")
                return false
            }

        // 先写旁路文件，最后替换内核配置：内核文件是提交点。
        // 反过来做的话，迁移时从内核文件裁掉的 ASR 条目会有一段时间既不在内核文件、
        // 也没写进 sidecar，中间崩溃它们就彻底没了。
        // 触碰任何文件之前先作废缓存（OCR r9 medium）：下面任一分支失败早退时
        // 盘上状态已经变过，同 mtime tick 内等长重写会让快路径命中陈旧签名。
        readCache = null
        // 主文件是提交点：旁路文件先写，但它们的新内容只在主文件换成之后才算生效。
        // 记下两份旁路写前的状态，主文件写失败时回滚，否则下一次 load 会把新旁路
        // 套到旧主配置上，等于一次返回 false 的保存被部分执行（OCR r1 high）。
        val asrSnapshot = sidecarSnapshot(asrFile(ctx))
        val metaSnapshot = sidecarSnapshot(metaFile(ctx))
        if (!writeAsr(ctx, asr)) {
            AppLog.w("ProviderStore", "写 ASR 供应商失败，保留原内核配置")
            return false
        }
        if (!writeMeta(ctx, all)) {
            AppLog.w("ProviderStore", "写供应商元数据失败，保留原内核配置")
            // ASR 已写、元数据没写成，整份保存不提交：ASR 也要退回写前内容。
            restoreSidecar(asrSnapshot)
            return false
        }
        // 原子替换：内核可能正好在这次写盘期间读取配置，直接 writeText 会让它读到
        // 半截 JSON，strict 解析失败后当作「没有任何供应商」，模型列表瞬间全空。
        val ok = writeTextAtomic(file, root.toString(2))
        if (!ok) {
            // 主文件没换成：两份旁路一起回滚，保持「要么全提交、要么全不动」。
            restoreSidecar(asrSnapshot)
            restoreSidecar(metaSnapshot)
        }
        // 写盘后签名已变，缓存自然失效；显式清掉避免 mtime 粒度粗时误命中。
        readCache = null
        return ok
    }

    /** 旁路文件写前快照：[existed] 记录写前是否存在，读不到原文时不能当不存在处理。 */
    private data class SidecarSnapshot(
        val file: File,
        val existed: Boolean,
        val text: String?,
    )

    private fun sidecarSnapshot(f: File): SidecarSnapshot {
        val existed = f.isFile
        return SidecarSnapshot(f, existed, if (existed) runCatching { f.readText() }.getOrNull() else null)
    }

    /** 把一份旁路文件退回写前状态；原文读不出来时只记日志，不删可能仍在的文件。 */
    private fun restoreSidecar(snap: SidecarSnapshot) {
        if (snap.existed && snap.text == null) {
            AppLog.w("ProviderStore", "无法读取 ${snap.file.name} 写前内容，跳过回滚")
            return
        }
        val ok =
            if (snap.existed) {
                // snap.text 可空（读原文失败时为 null）：上面已对 existed&&text==null
                // 提前返回，这里断言非空再写回。
                writeTextAtomic(snap.file, snap.text!!)
            } else {
                runCatching { snap.file.delete() }.getOrDefault(false)
            }
        if (!ok) AppLog.w("ProviderStore", "回滚 ${snap.file.name} 失败")
    }
}
