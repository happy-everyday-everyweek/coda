package com.coda.mobileui.core

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * 第三方聊天记录导入的执行器（#733）。
 *
 * 解析与转换的纯逻辑在 [DeepSeekImport]，这里负责读 zip、逐会话转换、
 * 经内核 `session/create` 的 importedHistory 落地，并汇总结果。
 *
 * ## 为什么不写 SessionCache
 *
 * SessionCache 是只读离线缓存，有 30 会话 / 5 会话消息 / 200 条上限且会被 prune 淘汰。
 * 写进去的会话不会出现在真实会话列表里，也无法继续对话。所以必须走内核建会话。
 *
 * ## 流式与上限
 *
 * 先把 Uri 落到私有临时文件（manifest 可能在包尾，流式读一遍拿不到），
 * 然后只解压选中的会话条目，不整包载入内存。单条目与总量都按实际读到的字节数判，
 * 不信任 ZipEntry 自报的大小。
 */
internal object ChatImportRunner {
    /** 一次导入的结果报告。 */
    data class Report(
        val imported: Int,
        val skipped: Int,
        val reasons: List<String>,
        val reject: DeepSeekImport.Reject? = null,
        /** 降级说明（丢掉了什么）；空表示没有降级。 */
        val degradations: String? = null,
    ) {
        fun summary(): String =
            if (reject != null) {
                // 半途失败不能报「未开始」（OCR #822）：已导入的会话要如实计数。
                if (imported > 0 || skipped > 0) {
                    "已导入 $imported 个会话，跳过 $skipped 个，随后中断：${reject.reason}"
                } else {
                    "导入未开始：${reject.reason}"
                }
            } else {
                buildString {
                    append("已导入 $imported 个会话")
                    if (skipped > 0) append("，跳过 $skipped 个")
                    if (reasons.isNotEmpty()) append("\n").append(reasons.take(5).joinToString("\n"))
                    if (reasons.size > 5) append("\n…另有 ${reasons.size - 5} 条")
                    // 降级必须如实披露：用户要知道「哪些内容没过来」，
                    // 否则会以为导入器漏了内容。
                    if (!degradations.isNullOrBlank()) append("\n").append(degradations)
                }
            }
    }

    /** 来源识别结果。 */
    enum class Source {
        CODA_BACKUP,
        DEEPSEEK,

        /** 其余四个经注册表识别的来源（#1107）；具体是哪个看 [Probe.adapterId]。 */
        CHATGPT,
        CODEX,
        CLAUDE_CODE,
        INTERCHANGE,
        UNKNOWN,
        ;

        companion object {
            /** 注册表 id → 来源；未登记的 id 归到 UNKNOWN。 */
            fun ofAdapter(id: String?): Source =
                when (id) {
                    ChatImportRegistry.ADAPTER_DEEPSEEK -> DEEPSEEK
                    ChatImportRegistry.ADAPTER_CHATGPT -> CHATGPT
                    ChatImportRegistry.ADAPTER_CODEX -> CODEX
                    ChatImportRegistry.ADAPTER_CLAUDE_CODE -> CLAUDE_CODE
                    ChatImportRegistry.ADAPTER_INTERCHANGE -> INTERCHANGE
                    else -> UNKNOWN
                }
        }
    }

    /** 一次物化后的探测结果（OCR #820）：来源识别与计数共用同一份临时文件。 */
    class Probe(
        val source: Source,
        /** 按 limit 截断后可导入的会话数；索引读不出为 0。 */
        val count: Int,
        /** 索引里的会话总数：大于 count 说明发生了截断，确认页必须如实披露。 */
        val totalInIndex: Int,
        /** 注册表适配器 id（仅 [Source.CHATGPT] 等四个来源有值）。 */
        val adapterId: String? = null,
        /** 面向用户的来源名，如「ChatGPT 官方导出」。 */
        val adapterTitle: String? = null,
        /** 该来源的能力说明：能带过来什么、带不过来什么。 */
        val capability: String? = null,
    )

    /** 来源识别 + 计数合并为一次落盘（原先各拷一遍整包，共三次 IO）。 */
    fun probe(
        ctx: Context,
        uri: Uri,
        limit: Int = DeepSeekImport.DEFAULT_SESSION_LIMIT,
    ): Probe =
        runCatching {
            withTempPackage(ctx, uri) { file -> probePrepared(file, limit) }
        }.getOrDefault(Probe(Source.UNKNOWN, 0, 0))

    /** 对已物化的包执行导入；[prepared] 由调用方负责删除。 */
    fun importPrepared(
        prepared: File,
        limit: Int = DeepSeekImport.DEFAULT_SESSION_LIMIT,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
        // 确认页已经识别过来源，这里沿用它的结论，避免为了判断走哪条路径
        // 再把聚合 JSON 读一遍（ChatGPT 的 conversations.json 可达几十 MB）。
        adapterId: String? = null,
        createSession: (JSONObject) -> Boolean,
    ): Report {
        // 不传 adapterId 时才现探一次。界面上唯一的生产调用方（SettingsDetailActivity）
        // 一定传：确认页已经识别过来源，走到这里再探一遍等于把最大的 conversations.json
        // 解析第二次（第三次在 ChatImportSources.import 内部）。这个回退只为
        // 测试与直接调用方保留，别在生产路径上新加调用点。
        val probe = if (adapterId == null) probePrepared(prepared, limit) else null
        val id = adapterId ?: probe?.adapterId
        // 注册表里的其余四个来源走通用转换路径（#1107）。
        if (id != null && id != ChatImportRegistry.ADAPTER_DEEPSEEK) {
            return ChatImportSources.import(prepared, id, limit, onProgress, isCancelled, createSession)
        }
        // 调用方没传 adapterId、回退探测也认不出任何来源（Coda 备份 / UNKNOWN）：
        // 不能落进下面的 DeepSeek 解析路径，那会给出一份误导的 DeepSeek 形态报告。
        if (adapterId == null && id == null) {
            val reason =
                if (probe?.source == Source.CODA_BACKUP) {
                    "这是 Coda 备份，请走「导入数据」而不是聊天记录导入"
                } else {
                    "不是 DeepSeek 导出，且未识别出支持的来源"
                }
            return Report(0, 0, listOf(reason))
        }
        val reasons = mutableListOf<String>()
        var imported = 0
        var skipped = 0
        return runCatching {
            run {
                val file = prepared
                if (!DeepSeekImport.withinLimit(file.length(), DeepSeekImport.MAX_TOTAL_BYTES)) {
                    return@run Report(0, 0, emptyList(), DeepSeekImport.Reject.TOO_LARGE)
                }
                ZipFile(file).use { zip ->
                    // 直接读中央目录里的条目数（OCR #822）：先 entries().toList()
                    // 会为百万级条目逐个分配对象，恰是这道闸门要挡的 OOM。
                    if (!DeepSeekImport.withinLimit(zip.size().toLong(), DeepSeekImport.MAX_ENTRIES.toLong())) {
                        return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.TOO_LARGE)
                    }
                    val manifestEntry =
                        zip.getEntry("manifest.json")
                            ?: return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.MISSING_MANIFEST)
                    val manifest =
                        runCatching { JSONObject(zip.readMetaLimited(manifestEntry) ?: return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.UNREADABLE_ARCHIVE)) }
                            .getOrNull()
                            ?: return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.UNREADABLE_ARCHIVE)
                    if (!DeepSeekImport.supportedManifest(manifest)) {
                        return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.UNSUPPORTED_VERSION)
                    }
                    val index =
                        readIndex(zip) ?: return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.MISSING_INDEX)
                    val picked = DeepSeekImport.pickRecent(index, limit)
                    if (picked.isEmpty()) {
                        return@use Report(0, 0, emptyList(), DeepSeekImport.Reject.NO_CONVERSATIONS)
                    }
                    var totalBytes = 0L
                    var done = 0
                    // 带标签的 for：取消与总量超限必须 break 整个循环。
                    // forEachIndexed 的 return 只跳过当前元素，剩余会话会继续
                    // 解压、继续追加重复的「已取消」理由，最后还报完成（#810）。
                    loop@ for (i in picked.indices) {
                        val meta = picked[i]
                        // 回调异常不能算包损坏：isCancelled 抛错按「已取消」处理，
                        // onProgress 抛错只丢一次进度刷新，不让整批以「压缩包损坏」中断。
                        if (runCatching { isCancelled() }.getOrDefault(true)) {
                            reasons.add("已取消，剩余 ${picked.size - i} 个未导入")
                            break@loop
                        }
                        runCatching { onProgress(i, picked.size) }
                        done = i + 1
                        val id = meta.optString("id")
                        val title = DeepSeekImport.trimTitle(meta.optString("title"))
                        val entry =
                            zip.getEntry("session_$id.json") ?: zip.getEntry("$id.json")
                        if (entry == null) {
                            skipped++
                            reasons.add("$title：包内找不到会话文件")
                            continue@loop
                        }
                        val bytes =
                            runCatching {
                                zip.getInputStream(entry).use { input ->
                                    readBounded(input, DeepSeekImport.MAX_HEAP_ENTRY_BYTES)
                                }
                            }.getOrNull()
                        if (bytes == null) {
                            skipped++
                            reasons.add("$title：会话文件过大或读取失败")
                            continue@loop
                        }
                        totalBytes += bytes.size
                        if (!DeepSeekImport.withinLimit(totalBytes, DeepSeekImport.MAX_TOTAL_BYTES)) {
                            reasons.add("已达整包解压上限，剩余会话未导入")
                            break@loop
                        }
                        val session =
                            runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                        if (session == null) {
                            skipped++
                            reasons.add("$title：会话 JSON 无法解析")
                            continue@loop
                        }
                        val messages = messageListOf(session)
                        val current =
                            session.optInt("current_message_id", -1).takeIf { it >= 0 }
                        val chain = DeepSeekImport.branchChain(messages, current)
                        val converted = DeepSeekImport.toImportMessages(chain)
                        if (converted.isEmpty()) {
                            skipped++
                            reasons.add("$title：没有可导入的消息")
                            continue@loop
                        }
                        val history =
                            DeepSeekImport.importedHistory(
                                title = title,
                                createdAt = meta.optLong("inserted_at", 0L).takeIf { it > 0 },
                                updatedAt = meta.optLong("updated_at", 0L).takeIf { it > 0 },
                                messages = converted,
                            )
                        if (runCatching { createSession(history) }.getOrDefault(false)) {
                            imported++
                        } else {
                            skipped++
                            reasons.add("$title：内核建会话失败")
                        }
                    }
                    // 取消/超限时不再报「全部完成」：进度停在真正处理到的位置。
                    runCatching { onProgress(done, picked.size) }
                    Report(imported, skipped, reasons)
                }
            }
        }.getOrElse { e ->
            AppLog.w(TAG, "DeepSeek 导入失败：${e.javaClass.simpleName}: ${e.message}")
            Report(imported, skipped, reasons + (e.message ?: "未知错误"), DeepSeekImport.Reject.UNREADABLE_ARCHIVE)
        }
    }

    /** 会话文件里的消息数组：兼容 messages 与 mapping 两种键名。 */
    private fun messageListOf(session: JSONObject): List<JSONObject> {
        val arr = session.optJSONArray("messages") ?: session.optJSONArray("mapping") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /**
     * 元数据条目限长读（OCR #822）：高压缩比索引可膨胀到数百 MB 堆。
     * manifest/索引远小于会话正文，独立用远低于 [DeepSeekImport.MAX_HEAP_ENTRY_BYTES]
     * 的预算，避免与会话单条上限重复占用堆。
     */
    private const val MAX_META_BYTES = 2 * 1024 * 1024
    private fun ZipFile.readMetaLimited(entry: java.util.zip.ZipEntry): String? =
        runCatching {
            getInputStream(entry).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (!DeepSeekImport.withinLimit(total.toLong(), MAX_META_BYTES.toLong())) return null
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrNull()

    private fun readIndex(zip: ZipFile): JSONArray? {
        val entry = zip.getEntry("chat_session_index.json") ?: return null
        return runCatching {
            val text = zip.readMetaLimited(entry) ?: return null
            // 索引可能直接是数组，也可能包在 {sessions:[...]} 里。
            if (text.trimStart().startsWith("[")) {
                JSONArray(text)
            } else {
                val o = JSONObject(text)
                o.optJSONArray("sessions") ?: o.optJSONArray("chat_sessions") ?: JSONArray()
            }
        }.getOrNull()
    }

    /**
     * 有界读入堆（#812）：超过 [limit] 立即抛错，不再继续分配。
     * ByteArrayOutputStream 翻倍扩容，无界读会在远未到磁盘预算时就 OOM。
     */
    internal fun readBounded(
        input: java.io.InputStream,
        limit: Long,
    ): ByteArray {
        val buf = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var read = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            read += n
            if (!DeepSeekImport.withinLimit(read, limit)) throw IllegalStateException("条目超过上限")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * 有界拷贝到临时文件（#811）：边拷边判，超过 [limit] 立即抛错并删除半成品。
     * 旧实现 input.copyTo 无上限，512MB 检查在拷贝之后，多 GB 文件会先填满
     * 数据分区；早先的探测路径甚至完全不查大小。
     */
    internal fun copyBounded(
        input: java.io.InputStream,
        tmp: File,
        limit: Long,
    ) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        FileOutputStream(tmp).use { out ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (!DeepSeekImport.withinLimit(total, limit)) {
                    out.close()
                    runCatching { tmp.delete() }
                    throw IllegalStateException("所选文件超过导入上限")
                }
                out.write(buf, 0, n)
            }
        }
    }

    /**
     * 物化一份可复用的包文件（OCR #820）：确认页探测一次、导入直接用同一份，
     * 不再为探测/计数/导入各拷一遍整包。调用方用完必须 [File.delete]。
     * 失败返回 null（半成品已删）。
     */
    fun materialize(
        ctx: Context,
        uri: Uri,
    ): File? =
        runCatching {
            val tmp = File(ctx.cacheDir, "chat-import-${System.nanoTime()}.zip")
            try {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    copyBounded(input, tmp, DeepSeekImport.MAX_TOTAL_BYTES)
                } ?: throw IllegalStateException("无法读取所选文件")
                tmp
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }.getOrNull()

    /** 对已物化的包探测来源与计数；不删除 [prepared]。 */
    fun probePrepared(
        prepared: File,
        limit: Int = DeepSeekImport.DEFAULT_SESSION_LIMIT,
    ): Probe =
        runCatching {
            // 裸 .jsonl / .json 不是 zip（Codex、Claude Code 常见形态），
            // 直接交给注册表，不要在这里当成损坏的压缩包拒掉。
            val zip = runCatching { ZipFile(prepared) }.getOrNull() ?: return@runCatching probeGeneric(prepared, limit)
            zip.use { z ->
                if (!DeepSeekImport.withinLimit(z.size().toLong(), DeepSeekImport.MAX_ENTRIES.toLong())) {
                    return@use Probe(Source.UNKNOWN, 0, 0)
                }
                val names =
                    z
                        .entries()
                        .asSequence()
                        .map { it.name }
                        .toList()
                // manifest 不是必需的：只有 Coda 备份与 DeepSeek 导出带它。
                val manifestEntry = z.getEntry("manifest.json")
                // 显式判空而不是靠 JSONObject("") 抛异常：读不出/超长时
                // manifest 为 null，落到下面 manifestEntry != null 当不认识。
                val manifest =
                    manifestEntry?.let { entry ->
                        z.readMetaLimited(entry)?.let { text ->
                            runCatching { JSONObject(text) }.getOrNull()
                        }
                    }
                when {
                    manifest?.optString("app") == "coda" -> {
                        Probe(Source.CODA_BACKUP, 0, 0)
                    }

                    manifest != null && DeepSeekImport.looksLikeDeepSeek(names, manifest) -> {
                        val index = readIndex(z) ?: return@use deepSeekProbe(0, 0)
                        deepSeekProbe(DeepSeekImport.pickRecent(index, limit).size, index.length())
                    }

                    // manifest 存在但既不是 Coda 也不是 DeepSeek，以及没有 manifest
                    // 的包：都交给注册表试一次（#1107）——一个通用格式的导出包完全
                    // 可能自带自己的 manifest.json，直接当「不认识」会把认得的包报
                    // 成不支持。
                    else -> {
                        probeGeneric(prepared, limit)
                    }
                }
            }
        }.getOrDefault(Probe(Source.UNKNOWN, 0, 0))

    private fun probeGeneric(
        prepared: File,
        limit: Int,
    ): Probe {
        val detected = ChatImportSources.detect(prepared, limit) ?: return Probe(Source.UNKNOWN, 0, 0)
        return Probe(
            source = Source.ofAdapter(detected.adapter.id),
            count = detected.count,
            totalInIndex = detected.total,
            adapterId = detected.adapter.id,
            adapterTitle = detected.adapter.title,
            capability = detected.adapter.capability,
        )
    }

    /**
     * DeepSeek 的探测结果也要带上适配器信息（#1107）。
     *
     * 确认页的标题与能力说明都取自 [Probe]，只给通用来源填会让 DeepSeek 的
     * 确认页退回一个笼统的「聊天记录」——它恰恰是用户最多的一条路径。
     */
    private fun deepSeekProbe(
        count: Int,
        total: Int,
    ): Probe {
        val adapter = ChatImportRegistry.byId(ChatImportRegistry.ADAPTER_DEEPSEEK)
        return Probe(
            source = Source.DEEPSEEK,
            count = count,
            totalInIndex = total,
            adapterId = adapter?.id,
            adapterTitle = adapter?.title,
            capability = adapter?.capability,
        )
    }

    /** 把 Uri 落到私有临时文件后交给 [block]，结束时一定删掉。 */
    private fun <T> withTempPackage(
        ctx: Context,
        uri: Uri,
        block: (File) -> T,
    ): T {
        val tmp = File(ctx.cacheDir, "chat-import-${System.nanoTime()}.zip")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                copyBounded(input, tmp, DeepSeekImport.MAX_TOTAL_BYTES)
            } ?: throw IllegalStateException("无法读取所选文件")
            return block(tmp)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private const val TAG = "ChatImport"
}
