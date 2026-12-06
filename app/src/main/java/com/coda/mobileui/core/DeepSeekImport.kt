package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * DeepSeek 官网导出包（v3）的解析与转换（#733）。
 *
 * 参考 DSH 官方插件 @deepseek-ai/dsh-deepseek-chat-import（MIT）的设计要点：
 * 会话是消息树、按 current_message_id 选分支、fragment 分类映射、
 * CONTENT_FILTER 轮次整轮略去、防御性上限。这里只实现解析与转换的纯逻辑，
 * 读 zip 与写会话由调用方负责。
 *
 * ## 落地通道的实际约束
 *
 * 内核 `session/create` 已支持 `importedHistory`，但它的 schema 是严格的：
 * `source` 只接受 claudeCode / sharedContext，`messages` 每条只有
 * `{role, content, timestamp}`——**content 是纯字符串**。
 *
 * 所以思考内容、搜索记录、图片都只能降级成文本写进 content，
 * 无法作为独立的 reasoning part 或附件卡片传入。这不是本实现偷懒，
 * 是通道本身不接受结构化内容；要真正保留结构需要扩内核 schema。
 */
internal object DeepSeekImport {
    /** 整包解压上限：与 DataBackup 的量级对齐，防止高压缩比包耗尽存储。 */
    const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

    /** 单条目解压后上限（磁盘预算，用于 withinLimits 的总量判定）。 */
    const val MAX_ENTRY_BYTES = 256L * 1024 * 1024

    /**
     * 单会话 JSON 的**堆内**上限（#812）。
     *
     * 256MB 是磁盘预算不是堆预算：Android 典型堆 256-512MB，
     * ByteArrayOutputStream 翻倍扩容会在远未到 256MB 时就 OOM。
     * 会话 JSON 几 MB 已属极大，8MB 足够宽裕又不会把进程拖垮。
     */
    const val MAX_HEAP_ENTRY_BYTES = 8L * 1024 * 1024

    /** 条目数上限。 */
    const val MAX_ENTRIES = 200_000

    /** 默认导入会话数上限。 */
    const val DEFAULT_SESSION_LIMIT = 1000

    /** 标题上限：按 UTF-8 字节算，不是字符数。 */
    private const val TITLE_MAX_BYTES = 80

    /** 拒绝原因：每种都要能直接展示给用户，不能只说「导入失败」。 */
    enum class Reject(
        val reason: String,
    ) {
        TOO_LARGE("导出包超过体积上限"),
        UNREADABLE_ARCHIVE("无法读取压缩包，文件可能已损坏"),
        MISSING_MANIFEST("包内缺少 manifest.json"),
        MISSING_INDEX("包内缺少 chat_session_index.json"),
        UNSUPPORTED_VERSION("导出格式版本不受支持，需要 v3"),
        NO_CONVERSATIONS("包内没有可导入的会话"),
    }

    /** fragment 映射后的类别。 */
    enum class PartKind {
        TEXT,
        REASONING,
    }

    data class Part(
        val kind: PartKind,
        val text: String,
    )

    /** 转换后的消息，字段与内核 importedHistory.messages 一一对应。 */
    data class ImportMessage(
        val role: String,
        val content: String,
        val timestamp: Long?,
    )

    /**
     * 取消息 id 的字符串形式（OCR #732）。
     *
     * 导出包里的 message_id/parent_id 既可能是整数也可能是字符串；统一按字符串
     * 索引，避免 optInt 把缺失/非数字 id 全压成 0（互相覆盖）、把字符串型
     * parent_id 截成 -1 而提前终止回溯。纯数字字符串归一成规范整数串，保证
     * "1" 与 1 能对上。
     */
    private fun idOf(
        message: JSONObject,
        key: String,
    ): String? =
        when (val v = message.opt(key)) {
            null, JSONObject.NULL -> null
            is Number -> v.toLong().toString()
            is String -> v.trim().let { it.toLongOrNull()?.toString() ?: it }.ifEmpty { null }
            else -> null
        }

    /** 排序用：只对整数/数字字符串取数值，非数字返回 null。 */
    private fun numericIdOf(message: JSONObject): Long? =
        when (val v = message.opt("message_id")) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }

    /**
     * 按 current_message_id 回溯当前分支，返回从根到该消息的有序链。
     *
     * 缺失时取 message_id 最大的那条作结尾（导出约定：id 递增）。
     * 用 seen 集合防环：真实导出里出现过父子互指，不设上限会死循环。
     */
    fun branchChain(
        messages: List<JSONObject>,
        currentMessageId: Int?,
    ): List<JSONObject> {
        if (messages.isEmpty()) return emptyList()
        // 缺 message_id 的条目不参与索引与回溯；同 id 只保留首条。
        val byId = LinkedHashMap<String, JSONObject>()
        messages.forEach { m ->
            idOf(m, "message_id")?.let { id -> if (!byId.containsKey(id)) byId[id] = m }
        }
        if (byId.isEmpty()) return emptyList()
        val tail =
            currentMessageId?.let { byId[it.toString()] }
                ?: byId.values.maxByOrNull { numericIdOf(it) ?: Long.MIN_VALUE }
                ?: return emptyList()
        val reversed = mutableListOf<JSONObject>()
        val seen = mutableSetOf<String>()
        var cursor: JSONObject? = tail
        while (cursor != null) {
            val id = idOf(cursor, "message_id") ?: break
            if (!seen.add(id)) break
            reversed.add(cursor)
            val parentId = idOf(cursor, "parent_id")
            val parentNum = parentId?.toLongOrNull()
            // 负数 id 视为无父节点（与旧行为一致），其余按字符串查表。
            cursor =
                if (parentId == null || (parentNum != null && parentNum < 0)) {
                    null
                } else {
                    byId[parentId]
                }
        }
        return reversed.reversed()
    }

    /**
     * fragment 到内容块的映射。
     *
     * THINK 归 REASONING，RESPONSE/TEXT 归正文；搜索与抓取降级为文本摘要行
     * （首期不做完整工具卡片）。未知类型按正文处理，不静默丢弃内容。
     */
    fun partsOf(message: JSONObject): List<Part> {
        val arr = message.optJSONArray("fragments") ?: return emptyList()
        val out = mutableListOf<Part>()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val content = f.optString("content")
            if (content.isBlank()) continue
            when (f.optString("type").uppercase()) {
                "THINK", "REASONING" -> out.add(Part(PartKind.REASONING, content))
                "SEARCH", "WEB_SEARCH" -> out.add(Part(PartKind.TEXT, "［联网搜索］$content"))
                "READ_LINK", "WEB_FETCH", "OPEN_URL" -> out.add(Part(PartKind.TEXT, "［打开网页］$content"))
                else -> out.add(Part(PartKind.TEXT, content))
            }
        }
        return out
    }

    /** 被内容过滤撤回的回答：整轮（含提问）都要略去。 */
    fun isWithdrawn(message: JSONObject): Boolean =
        // 只看助手回答（OCR low #827）：用户消息也可能带 CONTENT_FILTER，那样会把
        // 上一轮正常回答过的提问一起删掉，上下文出现无来由的缺口。
        message.optString("role").uppercase() == "ASSISTANT" &&
            message.optString("status").uppercase() == "CONTENT_FILTER"

    /** 非 FINISHED 的回答给一句可展示的失败说明；正常回答返回 null。 */
    fun failureNote(message: JSONObject): String? {
        val status = message.optString("status").uppercase()
        if (status.isEmpty() || status == "FINISHED" || status == "CONTENT_FILTER") return null
        if (message.optString("role").uppercase() != "ASSISTANT") return null
        return "［此回答未正常完成：$status］"
    }

    /**
     * 标题截断到 80 UTF-8 字节。
     *
     * 按字符逐个累加字节数，不能直接 cut 字节数组——那样会截出半个汉字，
     * 解码成乱码。空白标题给一个占位名，避免会话列表出现空白行。
     */
    fun trimTitle(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return "未命名会话"
        val sb = StringBuilder()
        var bytes = 0
        // 按码点遍历（OCR low #827）：按 UTF-16 char 走时预算可能正好卡在代理对中间，
        // 留下的孤立代理项编码后会变成 '?'／U+FFFD，正是这段代码要避免的乱码。
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val piece = String(Character.toChars(cp))
            val n = piece.toByteArray(Charsets.UTF_8).size
            if (bytes + n > TITLE_MAX_BYTES) break
            sb.append(piece)
            bytes += n
            i += Character.charCount(cp)
        }
        return sb.toString().ifEmpty { "未命名会话" }
    }

    /** 图片扩展名判定：只有这几种能作为附件展示，其余生成占位卡片。 */
    fun isImage(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("png", "jpg", "jpeg", "webp", "gif")
    }

    fun supportedManifest(manifest: JSONObject): Boolean = manifest.optInt("export_format_version", 0) == 3

    /** 是不是 DeepSeek 导出包：要有 v3 manifest 与索引，且不是 Coda 自家包。 */
    fun looksLikeDeepSeek(
        entryNames: List<String>,
        manifest: JSONObject,
    ): Boolean =
        manifest.optString("app") != "coda" &&
            supportedManifest(manifest) &&
            entryNames.contains("chat_session_index.json")

    /** 按 updated_at 倒序取最近 [limit] 个会话。 */
    fun pickRecent(
        index: JSONArray,
        limit: Int,
    ): List<JSONObject> {
        val all = (0 until index.length()).mapNotNull { index.optJSONObject(it) }
        return all.sortedByDescending { it.optLong("updated_at", 0L) }.take(limit.coerceAtLeast(0))
    }

    /** 时间戳单调不减（相等接受）。导入时要保证会话时间不倒退。 */
    fun monotonic(timestamps: List<Long>): Boolean = timestamps.zipWithNext().all { (a, b) -> a <= b }

    /**
     * 准入判定：磁盘条目预算与**堆内**预算都要满足（OCR #732）。
     *
     * 只校验 256MB 的磁盘预算会放行一个在 readBounded 阶段必 OOM 的条目；
     * [heapEntryBytes] 默认取 [entryBytes]（该条目会被整块读进堆），
     * 调用方知道真实堆占用时可显式传入。
     */
    fun withinLimits(
        entryBytes: Long,
        totalBytes: Long,
        entries: Int,
        heapEntryBytes: Long = entryBytes,
    ): Boolean =
        entryBytes <= MAX_ENTRY_BYTES &&
            heapEntryBytes <= MAX_HEAP_ENTRY_BYTES &&
            totalBytes <= MAX_TOTAL_BYTES &&
            entries <= MAX_ENTRIES

    /**
     * 把分支链转成内核可接受的消息序列。
     *
     * 三处降级都是通道约束导致的：思考内容并进正文（content 只接受字符串）、
     * 撤回轮次连同提问一起剔除、非 FINISHED 回答保留提问并追加失败说明。
     * 空正文的消息直接丢弃——内核 schema 要求 messages 非空且每条有内容。
     */
    fun toImportMessages(chain: List<JSONObject>): List<ImportMessage> {
        val out = mutableListOf<ImportMessage>()
        // 本轮待配对的 user 消息在 out 中的下标（OCR #732）。撤回轮次只能删
        // 与它配对的那条提问，不能简单删 out.last()——中间有消息因空正文被
        // 丢弃时，out.last() 会指向上一轮已经正常回答过的提问。
        var pendingUserIndex: Int? = null
        chain.forEach { m ->
            val role =
                when (m.optString("role").uppercase()) {
                    "USER" -> "user"

                    "ASSISTANT" -> "assistant"

                    // SYSTEM/TOOL 等角色内核 schema 不接受，不能默认改写成 assistant。
                    else -> return@forEach
                }
            if (isWithdrawn(m)) {
                // 撤回的回答连同它配对的那条提问一起删掉：只留提问会让上下文里
                // 出现一个没有回答的敏感问题，下一轮模型还会接着答它。
                pendingUserIndex?.let { if (it < out.size) out.removeAt(it) }
                pendingUserIndex = null
                return@forEach
            }
            val parts = partsOf(m)
            val body =
                parts.joinToString("\n\n") { p ->
                    if (p.kind == PartKind.REASONING) "［思考］${p.text}" else p.text
                }
            val note = failureNote(m)
            val content = listOf(body, note.orEmpty()).filter { it.isNotBlank() }.joinToString("\n\n")
            if (content.isBlank()) {
                // 空正文不写进 out：本轮没有可配对的提问，清空 pending，
                // 否则后面的撤回会把上一轮已正常回答过的 user 删掉。
                pendingUserIndex = null
                return@forEach
            }
            val ts = m.optLong("inserted_at", 0L).takeIf { it > 0 }
            // 只记 user 的下标；遇到 assistant 视为配对完成，清空 pending。
            pendingUserIndex = if (role == "user") out.size else null
            out.add(ImportMessage(role = role, content = content, timestamp = ts))
        }
        return out
    }

    /**
     * 组装 `session/create` 的 importedHistory 参数。
     *
     * source 固定用 claudeCode：内核的判别联合只接受 claudeCode 与 sharedContext，
     * 没有 deepseek 这一项。两者的消息结构完全相同（role/content/timestamp），
     * 借用 claudeCode 只是让 schema 通过，不代表内容来自 Claude。
     * 这一点必须记在案：将来内核加了 deepseek source 应当换过来。
     */
    fun importedHistory(
        title: String,
        createdAt: Long?,
        updatedAt: Long?,
        messages: List<ImportMessage>,
    ): JSONObject {
        // 内核 schema 要求 messages 至少一条（zcode-protocol 的 min(1)），空数组
        // 会在建会话时被判为非法参数；约束放在生成 payload 的地方，别只依赖调用方。
        require(messages.isNotEmpty()) { "importedHistory.messages 不能为空" }
        val arr = JSONArray()
        messages.forEach { m ->
            val o = JSONObject().put("role", m.role).put("content", m.content)
            m.timestamp?.let { o.put("timestamp", it) }
            arr.put(o)
        }
        val o =
            JSONObject()
                .put("source", "claudeCode")
                .put("title", trimTitle(title))
                .put("messages", arr)
        createdAt?.let { o.put("createdAt", it) }
        updatedAt?.let { o.put("updatedAt", it) }
        return o
    }
}
