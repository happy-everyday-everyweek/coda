package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/**
 * 会话摘要（session/list 与快照通用）。
 *
 * 快照解析出来的模型只读：字段都是 `val`，更新用 [copy] 整体替换列表项，
 * 避免 equals/hashCode/toString 随原地修改漂移（OCR #948）。
 */
data class ZSessionInfo(
    val id: String,
    val title: String,
    val status: String,
    val mode: String,
    val updatedAt: Long,
    val workspacePath: String?,
    val titleSource: String?,
)

/** 模型档位。 */
data class ZModelLevel(
    val value: String,
    val label: String,
)

/** 可用模型。字段只读，换档位/上下文窗口时用 [copy] 生成新实例（OCR #948）。 */
data class ZModelOption(
    val providerId: String,
    val modelId: String,
    val label: String,
    val providerLabel: String?,
    val contextWindow: Int,
    val levels: List<ZModelLevel>,
    val defaultLevel: String?,
) {
    val key: String get() = "$providerId/$modelId"
}

/** 斜杠命令。 */
data class ZSlashCommand(
    val name: String,
    val description: String,
    val inputHint: String?,
)

/** 快照里 url 可能是临时回填的 data URL，不能当路径，也不能直接作为 UI 或缓存键。 */
sealed interface ImageSource {
    data class Artifact(
        val ref: String,
        val fallback: Inline?,
    ) : ImageSource

    data class Local(
        val path: String,
    ) : ImageSource

    /** 只在 parseHistory 后台线程计算一次内容身份；不让 data URL 进入结构比较、日志或 LRU 键。 */
    class Inline internal constructor(
        internal val url: String,
        internal val offset: Int,
    ) : ImageSource {
        internal val id: String

        init {
            val digest = MessageDigest.getInstance("SHA-256")
            for (start in offset until url.length step IMAGE_CHUNK_CHARS) {
                val end = minOf(start + IMAGE_CHUNK_CHARS, url.length)
                digest.update(url.substring(start, end).toByteArray(Charsets.US_ASCII))
            }
            id = "inline:" + Base64.getEncoder().encodeToString(digest.digest())
        }

        override fun equals(other: Any?): Boolean = other is Inline && id == other.id

        override fun hashCode(): Int = id.hashCode()
    }
}

private const val ARTIFACT_SCHEME = "zcode-artifact://"

// 与 session-mapper.ts 的 SNAPSHOT_INLINE_IMAGE_DATA_URL_MAX_BYTES 对齐。只支持 ASCII base64。
private const val MAX_IMAGE_URL_CHARS = 20 * 1024 * 1024
internal const val IMAGE_CHUNK_CHARS = 64 * 1024
private val imageHeader = Regex("^data:image/[a-z0-9.+_-]+;base64,", RegexOption.IGNORE_CASE)

private fun encodeComponent(value: String): String =
    URLEncoder
        .encode(value, "UTF-8")
        .replace("+", "%20")
        .replace("%21", "!")
        .replace("%27", "'")
        .replace("%28", "(")
        .replace("%29", ")")
        .replace("%7E", "~")

internal fun String.isArtifactUrl(): Boolean = length > ARTIFACT_SCHEME.length && length <= 4096 && startsWith(ARTIFACT_SCHEME)

/** 内核写入的是 encodeURIComponent(sessionId)/encodeURIComponent(artifactId)，读权限仍由 v4 检查。 */
internal fun String.isSessionArtifact(sid: String): Boolean {
    if (sid.length !in 1..1024 || sid.isBlank() || length > 4096) return false
    val prefix = "$ARTIFACT_SCHEME${encodeComponent(sid)}/"
    if (!startsWith(prefix)) return false
    val encoded = substring(prefix.length)
    val id =
        try {
            URLDecoder.decode(encoded, "UTF-8")
        } catch (_: IllegalArgumentException) {
            return false
        }
    return id.isNotBlank() && id != "." && id != ".." && id.none { it == '/' || it == '\\' || it.isISOControl() } &&
        encodeComponent(id) == encoded
}

private fun imageSource(
    url: String,
    metadata: JSONObject?,
    sid: String?,
): ImageSource? {
    val inline =
        if (url.length <= MAX_IMAGE_URL_CHARS && url.startsWith("data:", ignoreCase = true)) {
            val offset = imageHeader.find(url.take(96))?.value?.length
            if (offset != null && offset < url.length) ImageSource.Inline(url, offset) else null
        } else {
            null
        }

    fun validRef(value: String) = value.isArtifactUrl() && (sid == null || value.isSessionArtifact(sid))

    val ref = metadata?.opt("artifactUri") as? String
    return when {
        ref != null && validRef(ref) -> ImageSource.Artifact(ref, inline)
        validRef(url) -> ImageSource.Artifact(url, null)
        url.startsWith("data:", ignoreCase = true) -> inline
        url.length <= 4096 && "://" !in url -> ImageSource.Local(url)
        else -> null
    }
}

/**
 * 消息部件。
 *
 * 各子类都是 `data class` 且字段只读：列表 diff / 去重按结构比较而不是引用身份，
 * 也不存在“先当键再原地改字段”导致 hashCode 漂移的路径（OCR #948）。
 */
sealed class ZPart {
    data class Text(
        val text: String,
    ) : ZPart()

    data class Reasoning(
        val text: String,
    ) : ZPart()

    data class ToolPart(
        val callId: String,
        val tool: String,
        val status: String,
        val input: String?,
        val output: String?,
        val title: String?,
        val durationMs: Long?,
        /** 所属父 Agent 工具调用 id：子代理内部产生的工具调用带此字段（协议 parentToolUseId）。 */
        val parentToolUseId: String? = null,
    ) : ZPart()

    /** 图片的 url 仅保留可供旧调用方使用的路径或 artifact；仅内联时为空，预览使用 imageSource。 */
    data class FilePart(
        val filename: String,
        val mime: String,
        val url: String,
        val sizeBytes: Long,
        val width: Int,
        val height: Int,
        val previewReady: Boolean,
        val imageSource: ImageSource? = null,
        val sessionId: String? = null,
        val messageId: String = "",
        val partIndex: Int = -1,
    ) : ZPart()
}

/** 消息。 */
class ZMessage(
    val id: String,
    val role: String,
) {
    var createdAt: Long = 0
    var completedAt: Long = 0
    val parts = mutableListOf<ZPart>()

    fun text(): String = parts.filterIsInstance<ZPart.Text>().joinToString("") { it.text }
}

/** 协议 JSON 解析（兼容两代字段命名）。 */
object ZParse {
    /** OCR #819：合成 id 警告限频，流式刷新不能每条消息每轮都刷一行日志。 */
    @Volatile
    private var lastSyntheticWarnAt = 0L

    fun parseMessages(result: JSONObject): List<ZMessage> = parseMessages(result, parseSessionIdFromSnapshot(result))

    internal fun parseMessages(
        result: JSONObject,
        sessionId: String?,
    ): List<ZMessage> {
        val arr = result.optJSONArray("messages") ?: return emptyList()
        val out = ArrayList<ZMessage>(arr.length())
        // 合成 id 的 (role, createdAt) 序号计数，作用域限于本次解析：同一份
        // 消息列表重复解析结果完全一致（可复现），且 (role, createdAt) 相同
        // 的消息也不会挤进同一格。跨会话碰撞由 hash 段与计数段共同压制。
        val syntheticSeq = HashMap<String, Int>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val info = m.optJSONObject("info") ?: JSONObject()
            // Android 的 optString 对显式 JSON null 返回字面量 "null"（非空，能通过
            // isNotEmpty 过滤），字段缺失时又返回 ""：两者都不能当成有效 id，否则
            // 不同消息会塌缩成同一个 "null" 键。id 与 messageId 都加 isNull 守卫。
            val rawId =
                info.optString("id").takeIf { it.isNotEmpty() && !info.isNull("id") }
                    ?: info.optString("messageId").takeIf { it.isNotEmpty() && !info.isNull("messageId") }
                    ?: ""
            // 缺 id 的消息不再整条丢弃（内容会凭空消失）：用不可变字段派生稳定合成 id。
            // OCR #819：种子不能含 parts 序列化——流式 delta 每轮都变，id 跟着变
            // 会让下游把每次刷新当成新消息。role + createdAt + 序号在流式期间不变。
            val createdAt = info.optJSONObject("time")?.optLong("created", 0L) ?: 0L
            val id =
                rawId.ifEmpty {
                    // 列表下标 i 在过滤/重排时会变化：i 参与种子会让既有消息在
                    // 某次快照里静默换 id，i 参与后缀则会让多条消息挤进同一格。
                    // 改用 (role, createdAt) 维度的序号计数，只依赖消息自身内容。
                    val seed = (info.optString("role").takeIf { !info.isNull("role") } ?: "") + "|" + createdAt
                    val seq = syntheticSeq.merge(seed, 1, Int::plus) ?: 1
                    "synthetic-" + Integer.toHexString(seed.hashCode()) + "-$seq"
                }
            if (rawId.isEmpty()) {
                val now = System.currentTimeMillis()
                if (now - lastSyntheticWarnAt >= 30_000L) {
                    lastSyntheticWarnAt = now
                    AppLog.w("ZParse", "消息缺少 id/messageId，使用合成 id（示例）：$id")
                }
            }
            // role 决定下游 user/assistant 渲染与过滤：显式 JSON null 不能落
            // 字面量 "null" 混进角色分支，缺失时保持空串语义（OCR r1）。
            val role = info.optString("role").takeIf { !info.isNull("role") } ?: ""
            val msg = ZMessage(id, role)
            msg.createdAt = createdAt
            msg.completedAt = info.optJSONObject("time")?.optLong("completed", 0L) ?: 0L
            val parts = m.optJSONArray("parts")
            if (parts != null) {
                for (j in 0 until parts.length()) {
                    val p = parts.optJSONObject(j) ?: continue
                    parsePart(p, id, j, sessionId)?.let { msg.parts += it }
                }
            }
            out += msg
        }
        return out
    }

    private fun parsePart(
        o: JSONObject,
        messageId: String,
        partIndex: Int,
        sessionId: String?,
    ): ZPart? =
        when (val t = o.optString("type")) {
            "text" -> {
                // text 是渲染正文：显式 JSON null 不能渲染成 "null" 气泡，
                // 落空串与「键缺失」同语义（OCR r1）。
                ZPart.Text(o.optString("text").takeIf { !o.isNull("text") } ?: "")
            }

            "reasoning" -> {
                ZPart.Reasoning(o.optString("text").takeIf { !o.isNull("text") } ?: "")
            }

            "tool" -> {
                val st = o.optJSONObject("state")
                // status 的值域是固定枚举（normalizeToolStatus 的 when 全列举），
                // 缺失/null 统一落 "pending"，与改动前语义一致；不能让 JSON null
                // 变成字面量 "null" 混进枚举。
                val status =
                    normalizeToolStatus(
                        st?.takeIf { !it.isNull("status") }?.optString("status")?.takeIf { it.isNotEmpty() } ?: "pending",
                    )
                val output =
                    when {
                        st == null -> null

                        // 缺失与显式 null 都不算有效值；显式空串是真实值（表示无输出），保留。
                        st.has("output") && !st.isNull("output") -> st.optString("output")

                        st.has("error") && !st.isNull("error") -> st.optString("error")

                        else -> null
                    }
                val duration =
                    st?.optJSONObject("time")?.let {
                        // 内核会把未完成的工具调用写成 "end": null，getLong 遇到 null 直接抛
                        // JSONException，整份快照解析就此中断、界面停在上一条消息上。
                        if (it.has("end") && !it.isNull("end") && it.has("start") && !it.isNull("start")) {
                            it.optLong("end") - it.optLong("start")
                        } else {
                            null
                        }
                    } ?: run {
                        val s = st?.optLong("startedAt", 0L) ?: 0L
                        val e = st?.optLong("completedAt", 0L) ?: 0L
                        if (s > 0 && e > 0) e - s else null
                    }
                ZPart.ToolPart(
                    // callId 是下游卡片/diff 的唯一键：缺失时不能都落空串（键冲突
                    // 会把更新归到错误卡片）。OCR #819：兜底种子改用消息 id + part 序号，
                    // 不能用整个 part JSON 哈希——status/output/耗时在流式期间每轮都变，
                    // callId 跟着变会让卡片重复或把更新归错。
                    // JSON null 同样不算有效值（optString 会给字面量 "null"），逐个 isNull 守卫。
                    callId =
                        o.optString("callID").takeIf { it.isNotEmpty() && !o.isNull("callID") }
                            ?: o.optString("callId").takeIf { it.isNotEmpty() && !o.isNull("callId") }
                            ?: o.optString("id").takeIf { it.isNotEmpty() && !o.isNull("id") }
                            ?: "anon-" + Integer.toHexString((messageId + "|" + partIndex).hashCode()),
                    // tool 名用于卡片标题与 toolLabel 映射：显式 JSON null 不能落
                    // 字面量 "null"，缺失时保持空串由渲染层兜底（OCR r1）。
                    tool = o.optString("tool").takeIf { !o.isNull("tool") } ?: "",
                    status = status,
                    // input 可能是对象、JSON 字符串或数组（协议变体）：
                    // optJSONObject 会把非对象形态静默丢成 null，改用 opt 归一化。
                    input = st?.opt("input")?.takeIf { it != JSONObject.NULL }?.toString(),
                    output = output,
                    title = st?.takeIf { !it.isNull("title") }?.optString("title")?.takeIf { it.isNotEmpty() },
                    durationMs = duration,
                    parentToolUseId =
                        sequenceOf(
                            ZWorkflowKit.parentToolUseIdOf(o),
                            ZWorkflowKit.parentToolUseIdOf(o.optJSONObject("metadata")),
                            ZWorkflowKit.parentToolUseIdOf(st),
                        ).firstOrNull { it.isNotEmpty() },
                )
            }

            "file" -> {
                // url 是附件的实际引用：显式 JSON null 会被 optString 读成字面量
                // "null"（非空，能绕过 isBlank 判断），生成打不开的破损附件（OCR #947）。
                val url = o.optString("url").takeIf { !o.isNull("url") } ?: ""
                if (url.isBlank()) {
                    // 空 url 的附件无法渲染或打开，只会留下破损占位：跳过并留痕。
                    AppLog.w("ZParse", "附件缺少 url，跳过：${o.optString("filename")}")
                    null
                } else {
                    val meta = o.optJSONObject("metadata")
                    val img = meta?.optJSONObject("image")
                    val mime = normalizeMime(o.optString("mime"))
                    val image = mime.startsWith("image/")
                    val source = if (image) imageSource(url, meta, sessionId) else null
                    ZPart.FilePart(
                        // filename 只做展示兜底：显式 JSON null 不能落字面量 "null"（OCR r1）。
                        filename = o.optString("filename").takeIf { it.isNotEmpty() && !o.isNull("filename") } ?: "附件",
                        mime = mime,
                        url =
                            when (source) {
                                is ImageSource.Artifact -> source.ref
                                is ImageSource.Local -> source.path
                                else -> if (image) "" else url
                            },
                        imageSource = source,
                        sessionId = sessionId,
                        messageId = messageId,
                        partIndex = partIndex,
                        sizeBytes = meta?.optLong("sizeBytes", 0L) ?: 0L,
                        width = img?.optInt("width", 0) ?: 0,
                        height = img?.optInt("height", 0) ?: 0,
                        previewReady = meta?.optString("recoverability") == "provider_ready",
                    )
                }
            }

            else -> {
                null
            }
        }

    fun normalizeToolStatus(raw: String): String =
        when (raw) {
            "pending", "scheduled" -> "scheduled"
            "running" -> "running"
            "completed" -> "completed"
            "error" -> "error"
            "denied" -> "denied"
            else -> raw
        }

    fun parseSessionInfos(result: JSONObject): List<ZSessionInfo> {
        val arr = result.optJSONArray("sessions") ?: return emptyList()
        val out = ArrayList<ZSessionInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            // sessionId/id 是会话键：JSON null 会被 optString 读成字面量 "null"，
            // 多个无 id 会话会塌缩成同一个键；缺失与 null 都必须跳过。
            val id =
                s.optString("sessionId").takeIf { it.isNotEmpty() && !s.isNull("sessionId") }
                    ?: s.optString("id").takeIf { it.isNotEmpty() && !s.isNull("id") }
                    ?: ""
            if (id.isEmpty()) continue
            out +=
                ZSessionInfo(
                    id = id,
                    title = s.optString("title").takeIf { !s.isNull("title") } ?: "",
                    // status/mode 是固定枚举（MainActivity 的 when 只认 running/
                    // waiting/paused/completed/error 与 build/plan 等），缺失或
                    // 显式 null 都不能落字面量 "null"，统一回退到原默认值。
                    status = if (!s.isNull("status")) s.optString("status") else "idle",
                    mode = if (!s.isNull("mode")) s.optString("mode") else "build",
                    updatedAt = s.optLong("updatedAt", 0L),
                    workspacePath =
                        s
                            .optJSONObject("workspace")
                            ?.takeIf {
                                !it.isNull("workspacePath")
                            }?.optString("workspacePath")
                            ?.takeIf { it.isNotEmpty() },
                    // titleSource 与相邻字段同属可选展示信息：显式 null 不能落字面量
                    // "null"，缺失/null 一律视为「没有来源」（OCR #947）。
                    titleSource = s.optString("titleSource").takeIf { it.isNotEmpty() && !s.isNull("titleSource") },
                )
        }
        return out
    }

    fun parseSessionIdFromSnapshot(root: JSONObject): String? =
        root
            .optJSONObject("session")
            ?.takeIf { !it.isNull("sessionId") }
            ?.optString("sessionId")
            ?.takeIf { it.isNotEmpty() }

    /**
     * 快照里的标题；null 表示「本次快照没有标题」，调用方必须跳过更新。
     * 空串是合法值（显式清空标题），与缺失区分开，避免无标题快照擦掉已有标题。
     */
    fun parseTitleFromSnapshot(root: JSONObject): String? {
        val session = root.optJSONObject("session") ?: return null
        if (!session.has("title") || session.isNull("title")) return null
        return session.optString("title")
    }

    /**
     * 附件 MIME 归一化：渲染层只认 image/ video/ audio/ text/ 与常见文档类型，
     * 其余（含空值）统一降为 application/octet-stream，走通用文件卡而不是破损预览。
     */
    internal fun normalizeMime(raw: String): String {
        val m = raw.trim().lowercase()
        if (m.isEmpty()) return "application/octet-stream"
        if (m.startsWith("image/") || m.startsWith("video/") || m.startsWith("audio/") || m.startsWith("text/")) return m
        return when (m) {
            "application/pdf", "application/json", "application/zip",
            "application/octet-stream",
            -> m

            else -> "application/octet-stream"
        }
    }

    fun parseStatusFromSnapshot(root: JSONObject): String =
        root.optJSONObject("session")?.takeIf { !it.isNull("status") }?.optString("status", "") ?: ""

    fun parseModeFromSnapshot(root: JSONObject): String =
        root.optJSONObject("session")?.takeIf { !it.isNull("mode") }?.optString("mode", "") ?: ""

    /** 解析 settings.model.available → 模型列表（当前模型的值域）。 */
    fun parseModelOptions(root: JSONObject): List<ZModelOption> {
        val settings = root.optJSONObject("settings") ?: return emptyList()
        val arr = settings.optJSONObject("model")?.optJSONArray("available") ?: return emptyList()
        val out = ArrayList<ZModelOption>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val ref = m.optJSONObject("ref") ?: continue
            // ref 的 providerId/modelId 是模型选择键：显式 JSON null 会被 optString
            // 读成字面量 "null"（非空、能通过 isEmpty 过滤），凑出可选中但永远选不
            // 中真实模型的 "null/null" 选项。缺失与 null 一律跳过（OCR r1）。
            val providerId = ref.optString("providerId").takeIf { it.isNotEmpty() && !ref.isNull("providerId") } ?: continue
            val modelId = ref.optString("modelId").takeIf { it.isNotEmpty() && !ref.isNull("modelId") } ?: continue
            val levels = ArrayList<ZModelLevel>()
            val reasoning = m.optJSONObject("reasoning")
            val larr = reasoning?.optJSONArray("levels")
            if (larr != null) {
                for (j in 0 until larr.length()) {
                    val l = larr.optJSONObject(j) ?: continue
                    // value 是档位键、label 是展示文案：显式 JSON null 都不能落
                    // 字面量 "null"，与 parseCurrentThoughtLevel 的守卫一致（OCR r1）。
                    val value = l.optString("value").takeIf { it.isNotEmpty() && !l.isNull("value") } ?: continue
                    val label = l.optString("label").takeIf { it.isNotEmpty() && !l.isNull("label") } ?: value
                    levels += ZModelLevel(value, label)
                }
            }
            out +=
                ZModelOption(
                    providerId = providerId,
                    modelId = modelId,
                    label = m.optString("label").takeIf { it.isNotEmpty() && !m.isNull("label") } ?: modelId,
                    providerLabel = m.optString("providerLabel").takeIf { it.isNotEmpty() && !m.isNull("providerLabel") },
                    contextWindow = m.optInt("contextWindow", 0),
                    // levels 是只读契约的一部分：解析时传入的是局部 ArrayList，
                    // 直接持有引用会让 copy() 共享同一可变列表，字段改 val 后仍可被
                    // 外部改写。落地前做一次防御性拷贝（OCR #948 / #1067 review）。
                    levels = levels.toList(),
                    defaultLevel = reasoning?.takeIf { !it.isNull("defaultLevel") }?.optString("defaultLevel")?.takeIf { it.isNotEmpty() },
                )
        }
        return out
    }

    /** 当前选择（settings.model.current）。 */
    fun parseCurrentSelection(root: JSONObject): Triple<String, String, String?>? {
        val settings = root.optJSONObject("settings") ?: return null
        val cur = settings.optJSONObject("model")?.optJSONObject("current") ?: return null
        // p/m 是模型选择键：缺失与显式 null（optString 会给字面量 "null"）
        // 都不能当成有效选择，保持原有的「空串判无效」语义。
        val p = if (!cur.isNull("providerId")) cur.optString("providerId") else ""
        val m = if (!cur.isNull("modelId")) cur.optString("modelId") else ""
        if (p.isEmpty() || m.isEmpty()) return null
        // reasoningLevel 是档位键：显式 null 会落字面量 "null"，没有任何模型有
        // 这个档位，界面会把所有档位都显示成未选中（OCR #947）。
        val level =
            cur
                .optJSONObject("options")
                ?.takeIf { !it.isNull("reasoningLevel") }
                ?.optString("reasoningLevel")
                ?.takeIf { it.isNotEmpty() }
        return Triple(p, m, level)
    }

    /** thoughtLevel 状态。 */
    fun parseThoughtLevels(root: JSONObject): List<ZModelLevel> {
        val settings = root.optJSONObject("settings") ?: return emptyList()
        val tl = settings.optJSONObject("thoughtLevel") ?: return emptyList()
        val arr = tl.optJSONArray("available") ?: return emptyList()
        val out = ArrayList<ZModelLevel>(arr.length())
        for (i in 0 until arr.length()) {
            val l = arr.optJSONObject(i) ?: continue
            // value 是档位键、label 是展示文案：显式 JSON null 都不能落
            // 字面量 "null"，与 parseCurrentThoughtLevel 的守卫一致（OCR r1）。
            val value = l.optString("value").takeIf { it.isNotEmpty() && !l.isNull("value") } ?: continue
            val label = l.optString("label").takeIf { it.isNotEmpty() && !l.isNull("label") } ?: value
            out += ZModelLevel(value, label)
        }
        return out
    }

    fun parseCurrentThoughtLevel(root: JSONObject): String? {
        val settings = root.optJSONObject("settings") ?: return null
        val tl = settings.optJSONObject("thoughtLevel") ?: return null
        // current/defaultLevel 是档位键：显式 JSON null 会被 optString 读成
        // 字面量 "null"（非空、能通过 isNotEmpty 过滤），必须 isNull 守卫。
        return tl.optString("current").takeIf { it.isNotEmpty() && !tl.isNull("current") }
            ?: tl.optString("defaultLevel").takeIf { it.isNotEmpty() && !tl.isNull("defaultLevel") }
    }

    /** 斜杠命令目录（快照里的 slashCommands）。 */
    fun parseSlashCommands(root: JSONObject): List<ZSlashCommand> {
        val arr = root.optJSONArray("slashCommands") ?: return emptyList()
        val out = ArrayList<ZSlashCommand>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            out +=
                ZSlashCommand(
                    // name 会拼成可执行的 "/name" 命令：显式 JSON null 不能落
                    // 字面量 "null"，与模型选择键的守卫一致（OCR r1）。
                    name = c.optString("name").takeIf { it.isNotEmpty() && !c.isNull("name") } ?: continue,
                    description = c.optString("description").takeIf { it.isNotEmpty() && !c.isNull("description") } ?: "",
                    // inputHint 是输入框占位提示：显式 null 不能渲染成 "null"（OCR #947）。
                    inputHint = c.optString("inputHint").takeIf { it.isNotEmpty() && !c.isNull("inputHint") },
                )
        }
        return out
    }

    /** 待办项（会话快照 todos）。 */
    data class ZTodo(
        val content: String,
        val status: String,
        val priority: String,
    )

    /** 解析快照待办：根级出现过 todos 就以它为准；只有完全没有这个键时才回退到 todoGroup。 */
    fun parseTodos(root: JSONObject): List<ZTodo> {
        // 根级 todos 存在但为空，说明当前确实没有待办；再回退到 todoGroup 会把
        // 上一轮遗留的旧列表又渲染出来，看起来像「刚清空的待办又回来了」。
        // OCR #819：显式 todos:null 与空数组同等对待——optJSONArray 对 JSON null
        // 也返回 null，直接穿透会把旧列表复活；键存在即参与更新，与 title/status 一致。
        if (root.has("todos")) {
            if (root.isNull("todos")) return emptyList()
            // 键存在即为权威：键在但不是数组（畸形/遗留 payload）时 optJSONArray
            // 返回 null，穿透回 todoGroups 会把刚清空的旧列表又渲染出来。
            // parseTodoArray(null) 返回 emptyList，正好把这种情况视为空。
            return parseTodoArray(root.optJSONArray("todos"))
        }
        val groups = root.optJSONArray("todoGroups") ?: return emptyList()
        for (i in groups.length() - 1 downTo 0) {
            val g = groups.optJSONObject(i) ?: continue
            val list = parseTodoArray(g.optJSONArray("todos"))
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun parseTodoArray(arr: JSONArray?): List<ZTodo> {
        if (arr == null) return emptyList()
        val out = ArrayList<ZTodo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // content 是待办正文、status/priority 是固定枚举（下游 when 全列举）：
            // 显式 JSON null 都不能落字面量 "null"，统一回退到默认值（OCR r1）。
            val content = o.optString("content").takeIf { it.isNotEmpty() && !o.isNull("content") } ?: continue
            out +=
                ZTodo(
                    content = content,
                    status = o.optString("status").takeIf { it.isNotEmpty() && !o.isNull("status") } ?: "pending",
                    priority = o.optString("priority").takeIf { it.isNotEmpty() && !o.isNull("priority") } ?: "medium",
                )
        }
        return out
    }
}
