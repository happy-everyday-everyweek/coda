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
            file.inputStream().use { readBoundedText(it, budget) }
        }.getOrNull()

    /**
     * 有界读成文本：边读字节边按 UTF-8 解码成 char，不在堆里同时放整份 byte[]
     * 与 String。
     *
     * 旧写法 `readBounded(it, limit).toString(Charsets.UTF_8)` 会同时持有：
     * 读取期的 ByteArrayOutputStream 缓冲（扩容瞬间可达 2× 预算）+ toByteArray
     * 副本 + String 的 char[]（UTF-16 约 2× 字节数）——一份 64MB 的 conversations.json
     * 峰值可逼近 190MB，在 256MB 堆上就在预算闸门之内 OOM。这里用 InputStreamReader
     * 流式解码，峰值降到 1× String + 一块固定缓冲。
     */
    private fun readBoundedText(
        input: java.io.InputStream,
        limit: Long,
    ): String {
        var total = 0L
        val counted =
            object : java.io.FilterInputStream(input) {
                private fun add(n: Int) {
                    if (n <= 0) return
                    total += n
                    if (!DeepSeekImport.withinLimit(total, limit)) throw IllegalStateException("条目超过上限")
                }

                override fun read(): Int = super.read().also { if (it >= 0) add(1) }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int = super.read(b, off, len).also { add(it) }
            }
        val sb = StringBuilder()
        java.io.InputStreamReader(counted, Charsets.UTF_8).use { reader ->
            val cbuf = CharArray(64 * 1024)
            while (true) {
                val n = reader.read(cbuf)
                if (n < 0) break
                sb.append(cbuf, 0, n)
            }
        }
        return sb.toString()
    }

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
        var done = 0
        // 流式：每解析出一份文档就立刻转历史、建会话、丢弃，堆里任一时刻只有
        // 当前这一份。原先先把全部 Document（含全部消息正文）攒进 docs 再起第二轮
        // 循环——ChatGPT 导出那种 64MB 的 conversations.json 还要叠加上解析出的
        // JSON 树，再叠一整份 Document 列表，移动端 256MB 堆很容易 OOM。
        // 同一段循环里上报进度，也就不会有「收集期报到 N/N、导入期又从 1 开始」
        // 的倒跳。
        val progress: (Int, Int) -> Unit = { index, total ->
            // 即使界面回调失败，取消时也要按实际尝试过的条目数计算剩余数。
            done = index
            runCatching { onProgress(done, total) }
        }
        val emit: (Interchange.Document) -> Unit = { doc ->
            // 降级计数必须在 toMessages 里累加：stepText 才是真正产出
            // 占位文本的地方，只看解析阶段会少报。
            val messages = Interchange.toMessages(doc, degradations)
            if (messages.isEmpty()) {
                skipped++
                reasons.add("${doc.title}：没有可导入的消息")
            } else {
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
        }
        // 取消时记录「已取消 / 剩余 N 个未导入」：done == 0 时 total 可能只是已解析
        // 出来的那部分（收集阶段被取消），说「剩余 N 个」会少报——只说「已取消」。
        val cancel: (Int) -> Unit = { total ->
            reasons.add(if (done == 0) "已取消" else "已取消，剩余 ${total - done} 个未导入")
        }
        return runCatching {
            // 不能用 `skipped += f()`：复合赋值先读 skipped 再求 f()，而 f() 里的
            // emit 会把同名的 skipped 也加一遍，结果把第二次加的值又覆盖回旧值。
            if (isZip(file)) {
                val streamSkipped =
                    ZipFile(file).use { zip ->
                        streamFromZip(zip, adapterId, limit, reasons, degradations, progress, isCancelled, emit, cancel)
                    }
                skipped += streamSkipped
            } else {
                val streamSkipped =
                    streamBare(file, adapterId, limit, reasons, degradations, progress, isCancelled, emit, cancel)
                skipped += streamSkipped
            }
            if (imported == 0 && skipped == 0) {
                // 取消导致的空集合不能说成「没有会话」——那是两回事：前者是用户
                // 自己停的，后者是来源真的没内容。cancel() 在 done == 0 时已经
                // 记过「已取消」，这里去重避免同一原因出现两次。
                if (runCatching { isCancelled() }.getOrDefault(true)) {
                    if ("已取消" !in reasons) reasons.add("已取消")
                } else {
                    reasons.add("没有可导入的会话")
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
     * 逐个吐出 conversation 列表里的会话（chatgpt 的 zip / 裸文件两条路径共用）。
     *
     * 进度与 emit 在同一段循环里：每份文档解析完立刻 emit（导入），没有
     * 「先攒全量再导入」，也不会出现两段进度混报的倒跳。
     */
    private fun streamConversations(
        conversations: List<JSONObject>,
        limit: Int,
        degradations: Interchange.Degradations,
        progress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
        emit: (Interchange.Document) -> Unit,
        cancel: (Int) -> Unit,
    ) {
        val total = minOf(conversations.size, limit)
        conversations.take(limit).forEachIndexed { i, c ->
            if (runCatching { isCancelled() }.getOrDefault(true)) {
                cancel(total)
                return
            }
            val doc = ChatSourceParsers.chatgpt(c, degradations)
            progress(i + 1, total)
            emit(doc)
        }
    }

    /**
     * 返回被跳过的条目数（读取失败、解析失败、不可用）：这些与 DeepSeek 路径
     * 的「读不出/解析不出/没消息」同样计入 Report.skipped，否则全是失败原因时
     * 会同时报「已导入 0 个」和「跳过 0 个」，还多一条误导的「没有可导入的会话」。
     */
    private fun streamFromZip(
        zip: ZipFile,
        adapterId: String,
        limit: Int,
        reasons: MutableList<String>,
        degradations: Interchange.Degradations,
        progress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
        emit: (Interchange.Document) -> Unit,
        cancel: (Int) -> Unit,
    ): Int {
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
                        // 计入跳过，避免 import() 的兜底再追加一条误导的「没有可导入的会话」。
                        return 1
                    }
                streamConversations(conversations, limit, degradations, progress, isCancelled, emit, cancel)
                return 0
            }

            else -> {
                // 三个按条目走的来源共用同一段循环：过滤 → 截断 → 取消检查
                // → 上报进度 → 有界读取 → 解析 → 可用性检查 → emit。原先每个来源
                // 抄一份，差别只在解析函数与读取上限上；分开写会各自漂移（例如
                // 新加的取消检查漏了一半），也容易把「显示 N 条、导进 0 条」这种
                // 识别/收集不一致的坑重新挖出来。
                val predicate = entryPredicate(adapterId)
                val parse = entryParser(adapterId, reasons, degradations)
                if (predicate == null || parse == null) {
                    reasons.add("暂不支持的来源：$adapterId")
                    return 0
                }
                val units = names.filter(predicate)
                val total = minOf(units.size, limit)
                var skipped = 0
                units.take(limit).forEachIndexed { i, name ->
                    if (runCatching { isCancelled() }.getOrDefault(true)) {
                        cancel(total)
                        return skipped
                    }
                    // 进度按「尝试到的位置」计：读取失败/解析失败也占一个位置，
                    // 否则跳过若干条后进度永远到不了 total。
                    progress(i + 1, total)
                    val text =
                        zip.readEntryText(name, parse.budget) ?: run {
                            skipped++
                            reasons.add("$name：条目过大或读取失败")
                            return@forEachIndexed
                        }
                    // 解析器自己通常会加具体原因（如 Interchange 的 JSON 无法解析）；
                    // 这里记下进入前的条数，解析失败且没加原因时补一条兜底——保证
                    // 「每个跳过都有原因」不依赖解析器的实现细节。
                    val reasonsBefore = reasons.size
                    val doc =
                        parse.parse(text, name) ?: run {
                            skipped++
                            if (reasons.size == reasonsBefore) reasons.add("$name：解析失败")
                            return@forEachIndexed
                        }
                    if (Interchange.usable(doc)) {
                        emit(doc)
                    } else {
                        skipped++
                        reasons.add("$name：没有可导入的内容")
                    }
                }
                return skipped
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

    /** 同 [streamFromZip]，返回被跳过的条目数。 */
    private fun streamBare(
        file: File,
        adapterId: String,
        limit: Int,
        reasons: MutableList<String>,
        degradations: Interchange.Degradations,
        progress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
        emit: (Interchange.Document) -> Unit,
        cancel: (Int) -> Unit,
    ): Int {
        // 先解析「怎么读、怎么解析」：不支持的来源在读取之前就拒绝——否则
        // entryParser 为 null 时会退回 64MB 预算把整个文件读进堆再丢弃。
        // 与 zip 条目路径共用同一个 entryParser，解析逻辑不会各写一份漂移。
        val chatGptArray = adapterId == ChatImportRegistry.ADAPTER_CHATGPT
        val parser = entryParser(adapterId, reasons, degradations)
        if (!chatGptArray && parser == null) {
            reasons.add("暂不支持的来源：$adapterId")
            return 0
        }
        if (!chatGptArray) {
            // 裸文件是「整份一个会话」：读取与解析可能几十秒，而这期间原本没有任何
            // 回调，用户看不到任何动静。先报一次 0/1 让界面知道在干活。chatgpt 的
            // 裸 conversations.json 是数组、条数解析前未知，报 0/1 会与随后的 1/N
            // 对不上，故跳过它。
            progress(0, 1)
        }
        val budget = parser?.budget ?: MAX_AGGREGATE_BYTES
        val text =
            readTextBounded(file, budget) ?: run {
                reasons.add("${file.name}：文件过大或读取失败")
                return 1
            }
        if (chatGptArray) {
            // 裸 conversations.json：整个数组都是会话。
            streamConversations(ChatSourceParsers.conversations(text), limit, degradations, progress, isCancelled, emit, cancel)
            return 0
        }
        if (runCatching { isCancelled() }.getOrDefault(true)) {
            cancel(1)
            return 0
        }
        val doc = parser?.parse?.invoke(text, file.name)
        if (doc != null) {
            if (Interchange.usable(doc)) {
                progress(1, 1)
                emit(doc)
                return 0
            }
            reasons.add("${file.name}：没有可导入的内容")
            return 1
        }
        return 1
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

    /** 文件名是否命中该适配器在注册表里登记的 markers（不再另抄一份字面量）。 */
    private fun matchesMarkers(
        adapterId: String,
        name: String,
    ): Boolean = ChatImportRegistry.byId(adapterId)?.markers?.any { name.contains(it) } == true

    private fun isCodexEntry(name: String): Boolean = name.endsWith(".jsonl") && matchesMarkers(ChatImportRegistry.ADAPTER_CODEX, name)

    private fun isClaudeEntry(name: String): Boolean =
        name.endsWith(".jsonl") && matchesMarkers(ChatImportRegistry.ADAPTER_CLAUDE_CODE, name)

    private fun isInterchangeEntry(name: String): Boolean = matchesMarkers(ChatImportRegistry.ADAPTER_INTERCHANGE, name)

    /** 读 zip 里某个条目的文本，超过 [limit] 视为不可读。 */
    private fun ZipFile.readEntryText(
        name: String,
        limit: Long,
    ): String? {
        val entry = getEntry(name) ?: return null
        return runCatching {
            getInputStream(entry).use { readBoundedText(it, limit) }
        }.getOrNull()
    }

    /**
     * 读 ChatGPT 的 conversations.json。
     *
     * 它是整个导出里唯一必须整份进堆的文件（会话打在一个数组里），
     * 因此单独给一条预算并在超限时返回 null，让调用方报「过大」而不是 OOM。
     */
    private fun ZipFile.readConversations(): List<JSONObject>? {
        // 注册表按 `contains("conversations.json")` 命中，嵌套路径（如
        // export/conversations.json）也会被识别为 ChatGPT；这里若只查
        // 顶层精确名字，就会出现「识别成 N 条、导入时读不到」。
        val entry =
            getEntry(CONVERSATIONS_NAME)
                ?: entries().asSequence().firstOrNull { it.name.endsWith("/$CONVERSATIONS_NAME") }
                ?: return null
        val text =
            runCatching {
                getInputStream(entry).use { readBoundedText(it, MAX_AGGREGATE_BYTES) }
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
        // 单趟扫描按优先级取第一个：原来的链式 firstOrNull 会把（最多 20 万条的）
        // 名字列表扫最多四遍。
        fun priority(name: String): Int =
            when {
                name == CONVERSATIONS_NAME || name.endsWith("/$CONVERSATIONS_NAME") -> 0
                name.endsWith(".jsonl") -> 1
                name.endsWith(".json") -> 2
                !name.endsWith("/") -> 3
                else -> Int.MAX_VALUE
            }
        val candidate =
            names
                .asSequence()
                .filter { priority(it) != Int.MAX_VALUE }
                .minByOrNull { priority(it) }
                ?: return ""
        val entry = getEntry(candidate) ?: return ""
        return runCatching { getInputStream(entry).use { readHead(it) } }.getOrDefault("")
    }

    private const val CONVERSATIONS_NAME = "conversations.json"
    private const val TAG = "ChatImportSources"
}
