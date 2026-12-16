package com.coda.mobileui.core

import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 通用聊天记录来源的识别与转换（#1107）。
 *
 * [ChatImportRegistry] 与 [ChatSourceParsers] 早就写好了，但生产入口只认
 * DeepSeek 与 Coda 备份两个硬编码来源，其余四个适配器在界面上看不到、
 * 也导不进来。这里把「注册表识别 → 各来源解析 → 统一 IR」这条链接上，
 * [ChatImportRunner] 只负责落盘与结果汇总。
 *
 * ## 两种输入形态
 *
 * Codex / Claude Code 的转录常常是**裸 .jsonl 文件**，ChatGPT 与 Interchange
 * 是**单个 .json**，只有 DeepSeek 是 zip。所以识别不能假定输入是压缩包：
 * 先看文件头是不是 zip，不是就按「单文件整体一个会话」处理。
 *
 * ## 上限
 *
 * ChatGPT 的 conversations.json 是所有会话打在一个文件里，必须整份读进堆
 * 才能拿到条数。它因此有一条独立预算 [MAX_AGGREGATE_BYTES]：超过就明确拒绝，
 * 而不是先 OOM 再报「未知错误」。逐会话的 JSONL 仍按单条目预算读。
 */
internal object ChatImportSources {
    /**
     * 单份聚合 JSON（ChatGPT 的 conversations.json）的堆预算。
     *
     * 比单条目预算 [DeepSeekImport.MAX_HEAP_ENTRY_BYTES] 大一个量级：
     * 一个几百会话的导出常见几十 MB，用 8MB 去卡等于这个来源永远导不进来。
     * 但它仍是有界的——无界读取会在导入前就把进程 OOM 掉。
     */
    const val MAX_AGGREGATE_BYTES = 64L * 1024 * 1024

    /** 识别结果。 */
    class Detection(
        val adapter: ChatImportRegistry.Adapter,
        /** 可导入会话数（已按 limit 截断）。 */
        val count: Int,
        /** 源里的会话总数；大于 [count] 说明发生了截断。 */
        val total: Int,
    )

    /**
     * 文件头是否是 zip（本地文件头 / 空目录档两种签名）。
     *
     * 必须循环读到 4 字节：和 [readHead] 同一个理由，`InputStream.read(byte[])`
     * 只保证返回至少一个字节，小文件上经常只给 1~2 字节，一次读不满就把真 zip
     * 判成非 zip。
     *
     * 不接受 `PK\x07\x08`（spanned archive 标记）：`ZipFile` 打不开这种文件，
     * 认了它只会在 [detect] 里抛异常、被吞成「未知来源」，不如这里就判否，
     * 让调用方走裸文件路径。
     */
    private fun isZip(file: File): Boolean =
        runCatching {
            file.inputStream().use { input ->
                val head = ByteArray(4)
                var filled = 0
                while (filled < head.size) {
                    val n = input.read(head, filled, head.size - filled)
                    if (n <= 0) return@use false
                    filled += n
                }
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    (
                        (head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                            (head[2] == 0x05.toByte() && head[3] == 0x06.toByte())
                    )
            }
        }.getOrDefault(false)

    /**
     * 识别来源并计数。
     *
     * DeepSeek 与 Coda 备份由 [ChatImportRunner] 自己识别（它们的结构更特殊，
     * 需要读索引），走到这里的一定是其余四个来源。
     */
    fun detect(
        file: File,
        limit: Int = DeepSeekImport.DEFAULT_SESSION_LIMIT,
    ): Detection? =
        runCatching {
            if (isZip(file)) {
                detectInZip(file, limit)
            } else {
                detectBare(file, limit)
            }
        }.getOrNull()

    private fun detectInZip(
        file: File,
        limit: Int,
    ): Detection? =
        ZipFile(file).use { zip ->
            if (!DeepSeekImport.withinLimit(zip.size().toLong(), DeepSeekImport.MAX_ENTRIES.toLong())) return null
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            val head = zip.headText(names)
            val adapter = ChatImportRegistry.probe(null, names, head) ?: return null
            if (adapter.id == ChatImportRegistry.ADAPTER_CHATGPT) {
                val conversations = zip.readConversations() ?: return Detection(adapter, 0, 0)
                return Detection(adapter, minOf(conversations.size, limit), conversations.size)
            }
            // DeepSeek 不走按条目路径（它只以带 manifest 的 zip 出现），
            // 但注册表按 `chat_session_index.json` 标记仍会命中它；此时
            // entryPredicate 返回 null，再 return null 会让上层显示「没能识别出
            // 支持的格式」——与 detectBare 的显式拒绝保持一致。
            if (adapter.id == ChatImportRegistry.ADAPTER_DEEPSEEK) return null
            // 其余来源按条目计。谓词与 collectFromZip 共用 [entryPredicate]，
            // 免得新增来源时只改了识别漏了收集——那会变成「显示 N 条、导进 0 条」。
            val predicate = entryPredicate(adapter.id) ?: return null
            val units = names.filter(predicate)
            // 格式认出来了、但没有对应条目：返回 0 条的 Detection 而不是 null。
            // 返回 null 会让上层显示「没能识别出支持的格式」——那是误导，格式是
            // 认得的，只是包里没有内容；0 条会走「包里没有可导入的会话」那条更
            // 准确的分支，与上面 chatgpt 分支的处理一致。
            if (units.isEmpty()) return Detection(adapter, 0, 0)
            Detection(adapter, minOf(units.size, limit), units.size)
        }

    /** 裸文件：整份就是一个会话（Codex/Claude Code 的 .jsonl、Interchange 的 .json）。 */
    private fun detectBare(
        file: File,
        limit: Int,
    ): Detection? {
        val head = readHead(file)
        if (head.isBlank()) return null
        val adapter = ChatImportRegistry.probe(null, listOf(file.name), head) ?: return null
        // DeepSeek 的单文件形态不存在（它一定是带索引的 zip）；其余来源的裸文件
        // 都是「一个文件一个会话」，直接按 1 计。
        if (adapter.id == ChatImportRegistry.ADAPTER_DEEPSEEK) return null
        // 例外：裸的 conversations.json 里是整个数组，一个文件 N 个会话。
        // 按 1 报会让确认页写「将导入 1 个会话」而实际导入 N 个。
        if (adapter.id == ChatImportRegistry.ADAPTER_CHATGPT) {
            val text = readTextBounded(file) ?: return Detection(adapter, 0, 0)
            val count = ChatSourceParsers.conversations(text).size
            return Detection(adapter, minOf(count, limit), count)
        }
        return Detection(adapter, 1, 1)
    }

    /** 整份读入（有界）：只有聚合 JSON 需要，超过预算返回 null。 */
    private fun readTextBounded(
        file: File,
        budget: Long = MAX_AGGREGATE_BYTES,
    ): String? =
        runCatching {
            file.inputStream().use { ChatImportRunner.readBounded(it, budget).toString(Charsets.UTF_8) }
        }.getOrNull()

    /**
     * 读文件头的 [ChatImportRegistry.HEAD_BYTES] 字节。
     *
     * 必须循环读：`InputStream.read(byte[])` 只保证返回「至少一个字节」，
     * 压缩流上经常只给几百字节。只读一次的话试读内容被截短，
     * 结构标记落在后面就会识别失败——这类失败只在真机的大文件上出现。
     */
    private fun readHead(input: java.io.InputStream): String {
        val buf = ByteArray(ChatImportRegistry.HEAD_BYTES)
        var filled = 0
        while (filled < buf.size) {
            val n = input.read(buf, filled, buf.size - filled)
            if (n <= 0) break
            filled += n
        }
        return if (filled == 0) "" else String(buf, 0, filled, Charsets.UTF_8)
    }

    private fun readHead(file: File): String = runCatching { file.inputStream().use { readHead(it) } }.getOrDefault("")

    /** 导入识别结果；[file] 必须是 [detect] 用过的同一份。 */
    fun import(
        file: File,
        adapterId: String,
        limit: Int = DeepSeekImport.DEFAULT_SESSION_LIMIT,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
        createSession: (JSONObject) -> Boolean,
    ): ChatImportRunner.Report {
        val reasons = mutableListOf<String>()
        val degradations = Interchange.Degradations()
        var imported = 0
        var skipped = 0
        return runCatching {
            val docs = mutableListOf<Interchange.Document>()
            if (isZip(file)) {
                ZipFile(file).use { zip ->
                    collectFromZip(zip, adapterId, limit, reasons, docs, degradations, onProgress, isCancelled)
                }
            } else {
                collectBare(file, adapterId, limit, reasons, docs, degradations, onProgress, isCancelled)
            }
            if (docs.isEmpty()) {
                // 取消导致的空集合不能说成「没有会话」——那是两回事：前者是用户
                // 自己停的，后者是来源真的没内容。
                reasons.add(
                    if (runCatching { isCancelled() }.getOrDefault(true)) "已取消" else "没有可导入的会话",
                )
                return@runCatching ChatImportRunner.Report(0, 0, reasons, degradations = degradations.summary())
            }
            val total = docs.size
            var done = 0
            // 带标签的 for：取消必须 break 整个循环，而不是只跳过当前项。
            loop@ for (doc in docs) {
                if (runCatching { isCancelled() }.getOrDefault(true)) {
                    reasons.add("已取消，剩余 ${total - done} 个未导入")
                    break@loop
                }
                done++
                runCatching { onProgress(done, total) }
                // 降级计数必须在 toMessages 里累加：stepText 才是真正产出
                // 占位文本的地方，只看解析阶段会少报。
                val messages = Interchange.toMessages(doc, degradations)
                if (messages.isEmpty()) {
                    skipped++
                    reasons.add("${doc.title}：没有可导入的消息")
                    continue@loop
                }
                val history =
                    DeepSeekImport.importedHistory(
                        title = doc.title,
                        createdAt = doc.createdAt,
                        updatedAt = doc.updatedAt,
                        messages = messages,
                    )
                if (runCatching { createSession(history) }.getOrDefault(false)) {
                    imported++
                } else {
                    skipped++
                    reasons.add("${doc.title}：内核建会话失败")
                }
            }
            ChatImportRunner.Report(imported, skipped, reasons, degradations = degradations.summary())
        }.getOrElse { e ->
            AppLog.w(TAG, "通用导入失败：${e.javaClass.simpleName}: ${e.message}")
            // 降级计数不能跟着异常一起丢：解析阶段可能已经记下「丢了多少内容」，
            // 异常发生在后面时用户仍需要知道这些丢失。
            ChatImportRunner.Report(
                imported,
                skipped,
                reasons + (e.message ?: "未知错误"),
                degradations = degradations.summary(),
            )
        }
    }

    /**
     * 各来源在 zip 里算「一个会话」的条目谓词。
     *
     * 识别（[detectInZip]）与收集（[collectFromZip]）必须用同一份判断：
     * 两边各写一遍的话，新增来源时漏改一侧，界面会显示 N 条而实际只导进 0 条。
     */
    private fun entryPredicate(adapterId: String): ((String) -> Boolean)? =
        when (adapterId) {
            ChatImportRegistry.ADAPTER_CODEX -> ::isCodexEntry
            ChatImportRegistry.ADAPTER_CLAUDE_CODE -> ::isClaudeEntry
            ChatImportRegistry.ADAPTER_INTERCHANGE -> ::isInterchangeEntry
            else -> null
        }

    /**
     * 收集 conversation 列表里的会话（chatgpt 的 zip / 裸文件两条路径共用）。
     *
     * 这里**不**发进度：import 循环随后会以同一总量逐个上报，两段进度混报会让
     * 进度条从「15/15」倒退回「1/15」。取消仍然可在解析阶段生效——单个条目
     * 允许到 64MB，几十个就是分钟级。
     */
    private fun collectConversations(
        conversations: List<JSONObject>,
        limit: Int,
        out: MutableList<Interchange.Document>,
        degradations: Interchange.Degradations,
        isCancelled: () -> Boolean,
    ) {
        conversations.take(minOf(conversations.size, limit)).forEach { c ->
            if (runCatching { isCancelled() }.getOrDefault(true)) return
            out.add(ChatSourceParsers.chatgpt(c, degradations))
        }
    }

    private fun collectFromZip(
        zip: ZipFile,
        adapterId: String,
        limit: Int,
        reasons: MutableList<String>,
        out: MutableList<Interchange.Document>,
        degradations: Interchange.Degradations,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val names =
            zip
                .entries()
                .asSequence()
                .map { it.name }
                .toList()
        when (adapterId) {
            ChatImportRegistry.ADAPTER_CHATGPT -> {
                val conversations =
                    zip.readConversations() ?: run {
                        reasons.add("conversations.json 读取失败或过大")
                        return
                    }
                collectConversations(conversations, limit, out, degradations, isCancelled)
            }

            else -> {
                // 三个按条目走的来源共用同一段循环：过滤 → 截断 → 取消检查
                // → 有界读取 → 解析 → 可用性检查 → 进度。原先每个来源抄一份，
                // 差别只在解析函数与读取上限上；分开写会各自漂移（例如新加的
                // 取消检查漏了一半），也容易把「显示 N 条、导进 0 条」这种
                // 识别/收集不一致的坑重新挖出来。
                val predicate = entryPredicate(adapterId)
                val parse = entryParser(adapterId, reasons, degradations)
                if (predicate == null || parse == null) {
                    reasons.add("暂不支持的来源：$adapterId")
                    return
                }
                val units = names.filter(predicate)
                units.take(limit).forEach { name ->
                    if (runCatching { isCancelled() }.getOrDefault(true)) return
                    val text =
                        zip.readEntryText(name, parse.budget) ?: run {
                            reasons.add("$name：条目过大或读取失败")
                            return@forEach
                        }
                    val doc = parse.parse(text, name) ?: return@forEach
                    if (Interchange.usable(doc)) out.add(doc) else reasons.add("$name：没有可导入的内容")
                    // 不在收集阶段发进度：与 collectConversations 一致。否则收集
                    // 阶段先报到 N/N，随后的导入循环又从 1 重新上报，进度条倒跳。
                }
            }
        }
    }

    /** 按条目导入的来源：读多大、怎么解析。 */
    private data class EntryParser(
        val budget: Long,
        val parse: (String, String) -> Interchange.Document?,
    )

    /**
     * 每个「一个文件一个会话」的来源怎么读与怎么解析。
     *
     * 与 [entryPredicate] 成对：识别阶段只数条目，收集阶段才真要解析，
     * 但两边的条目判断必须来自同处。
     */
    private fun entryParser(
        adapterId: String,
        reasons: MutableList<String>,
        degradations: Interchange.Degradations,
    ): EntryParser? =
        when (adapterId) {
            ChatImportRegistry.ADAPTER_CODEX -> {
                EntryParser(DeepSeekImport.MAX_HEAP_ENTRY_BYTES) { text, _ ->
                    ChatSourceParsers.codex(ChatSourceParsers.jsonlEvents(text))
                }
            }

            ChatImportRegistry.ADAPTER_CLAUDE_CODE -> {
                EntryParser(DeepSeekImport.MAX_HEAP_ENTRY_BYTES) { text, _ ->
                    ChatSourceParsers.claudeCode(ChatSourceParsers.jsonlEvents(text))
                }
            }

            ChatImportRegistry.ADAPTER_INTERCHANGE -> {
                EntryParser(MAX_AGGREGATE_BYTES) { text, name ->
                    parseInterchange(text, name, reasons, degradations)
                }
            }

            else -> {
                null
            }
        }

    private fun collectBare(
        file: File,
        adapterId: String,
        limit: Int,
        reasons: MutableList<String>,
        out: MutableList<Interchange.Document>,
        degradations: Interchange.Degradations,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        // 裸文件是「整份一个会话」：读取与解析可能几十秒，而这期间原本没有任何
        // 回调，用户看不到任何动静。先报一次 0/1 让界面知道在干活（主循环随后
        // 会报 1/1）。chatgpt 的裸 conversations.json 是数组、条数解析前未知，
        // 报 0/1 会与随后的 1/N 对不上，故跳过它。
        if (adapterId != ChatImportRegistry.ADAPTER_CHATGPT) {
            runCatching { onProgress(0, 1) }
        }
        // 与 zip 条目路径共用同一预算：entryParser 里登记的 budget 在裸文件上
        // 同样生效，否则同一份转录打包与否会得到不同的接受上限。
        val budget = entryParser(adapterId, reasons, degradations)?.budget ?: MAX_AGGREGATE_BYTES
        val text =
            readTextBounded(file, budget) ?: run {
                reasons.add("${file.name}：文件过大或读取失败")
                return
            }
        val doc =
            when (adapterId) {
                ChatImportRegistry.ADAPTER_CODEX -> {
                    ChatSourceParsers.codex(ChatSourceParsers.jsonlEvents(text))
                }

                ChatImportRegistry.ADAPTER_CLAUDE_CODE -> {
                    ChatSourceParsers.claudeCode(ChatSourceParsers.jsonlEvents(text))
                }

                ChatImportRegistry.ADAPTER_INTERCHANGE -> {
                    parseInterchange(text, file.name, reasons, degradations)
                }

                ChatImportRegistry.ADAPTER_CHATGPT -> {
                    // 裸 conversations.json：整个数组都是会话。
                    collectConversations(ChatSourceParsers.conversations(text), limit, out, degradations, isCancelled)
                    null
                }

                else -> {
                    reasons.add("暂不支持的来源：$adapterId")
                    return
                }
            }
        if (doc != null) {
            if (Interchange.usable(doc)) out.add(doc) else reasons.add("${file.name}：没有可导入的内容")
        }
    }

    /**
     * 解析一份 Interchange 文档或 bundle。
     *
     * bundle 带 sha256 指纹，不符必须拒绝：半截或被改写的 bundle 导进去
     * 就是一段错误的历史，比不导更糟。
     */
    private fun parseInterchange(
        text: String,
        name: String,
        reasons: MutableList<String>,
        degradations: Interchange.Degradations,
    ): Interchange.Document? {
        val json =
            runCatching { JSONObject(text) }.getOrNull() ?: run {
                reasons.add("$name：JSON 无法解析")
                return null
            }
        // bundle 形态：payload 是文档正文，sha256 是它的指纹。
        val payload = json.optString("payload")
        if (payload.isNotEmpty()) {
            // 只要有 payload 就必须校验，不再要求 sha256 字段存在：
            // bundleIntact 对缺失/空摘要返回 false（fail-closed），
            // 而旧写法的 `&& json.has("sha256")` 是 fail-open——把摘要字段
            // 删掉就能跳过指纹校验，最后靠 v1 结构检查拦住、报成
            // 「不是 Interchange v1 文档」，把校验失败说成了格式问题。
            if (!Interchange.bundleIntact(payload, json.optString("sha256"))) {
                reasons.add("$name：bundle 指纹校验未通过")
                return null
            }
            val inner =
                runCatching { JSONObject(payload) }.getOrNull() ?: run {
                    reasons.add("$name：bundle 正文无法解析")
                    return null
                }
            return Interchange.parse(inner, degradations) ?: run {
                reasons.add("$name：不是 Interchange v1 文档")
                null
            }
        }
        return Interchange.parse(json, degradations) ?: run {
            reasons.add("$name：不是 Interchange v1 文档")
            null
        }
    }

    private fun isCodexEntry(name: String): Boolean =
        name.endsWith(".jsonl") && (name.contains("rollout-") || name.contains(".codex/sessions/"))

    private fun isClaudeEntry(name: String): Boolean = name.contains(".claude/projects/") && name.endsWith(".jsonl")

    private fun isInterchangeEntry(name: String): Boolean = name.endsWith(".dshbundle.json") || name.endsWith(".interchange.json")

    /** 读 zip 里某个条目的文本，超过 [limit] 视为不可读。 */
    private fun ZipFile.readEntryText(
        name: String,
        limit: Long,
    ): String? {
        val entry = getEntry(name) ?: return null
        return runCatching {
            getInputStream(entry).use { ChatImportRunner.readBounded(it, limit).toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    /**
     * 读 ChatGPT 的 conversations.json。
     *
     * 它是整个导出里唯一必须整份进堆的文件（会话打在一个数组里），
     * 因此单独给一条预算并在超限时返回 null，让调用方报「过大」而不是 OOM。
     */
    private fun ZipFile.readConversations(): List<JSONObject>? {
        val entry = getEntry("conversations.json") ?: return null
        val text =
            runCatching {
                getInputStream(entry).use { ChatImportRunner.readBounded(it, MAX_AGGREGATE_BYTES).toString(Charsets.UTF_8) }
            }.getOrNull() ?: return null
        return ChatSourceParsers.conversations(text)
    }

    /**
     * 取一段试读文本供注册表识别。
     *
     * 优先读声明了结构标记的条目（conversations.json / jsonl / json），
     * 都读不到就退回第一个非目录条目。只要 64KB，不为了判类型把大文件读进内存。
     */
    private fun ZipFile.headText(names: List<String>): String {
        val candidate =
            names.firstOrNull { it == "conversations.json" }
                ?: names.firstOrNull { it.endsWith(".jsonl") }
                ?: names.firstOrNull { it.endsWith(".json") }
                ?: names.firstOrNull { !it.endsWith("/") }
                ?: return ""
        val entry = getEntry(candidate) ?: return ""
        return runCatching { getInputStream(entry).use { readHead(it) } }.getOrDefault("")
    }

    private const val TAG = "ChatImportSources"
}
