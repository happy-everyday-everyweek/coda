package com.coda.mobileui.core

/**
 * Canonical PA 契约（S2-0101 / S2-0104）——Kotlin 侧唯一实现。
 *
 * 与 `platform/contracts/hlc.mjs`、`platform/contracts/pa.mjs` 严格同源：
 * - HLC `PPPPPPPPPPPPPPP:CCCCCC:node`，全序 = 物理毫秒 → 计数器 → 节点 → 消息 ID（码点序）；
 * - 消息字段 `paId/sourceNode/role/content/attachments/replyTo/seq/ts/hlc/origin`；
 * - 合并按 ID 去重、同 ID 分叉按规范化 JSON 取较小者、结果与到达顺序无关。
 *
 * 禁止在 Android 其它地方再定义 PA 排序/去重/字段名；需要旧格式时用 [PaCompat] 映射。
 */
object PaCanonical {
    const val SCHEMA_VERSION = 1
    val ROLES = setOf("user", "assistant", "system")
    val ORIGINS = setOf("local", "sync", "migration")

    private val HLC_PATTERN = Regex("^(\\d{15}):(\\d{6}):([A-Za-z0-9_.-]+)$")

    data class Hlc(
        val physical: Long,
        val counter: Int,
        val node: String,
    )

    /** 码点序比较；等价于 JS 的 `<`，与 Rust `str::cmp` 对 ASCII/UTF-8 一致。 */
    fun compareStrings(
        a: String,
        b: String,
    ): Int =
        when {
            a == b -> 0
            a < b -> -1
            else -> 1
        }

    fun formatHlc(
        physical: Long,
        counter: Int,
        nodeId: String,
    ): String {
        require(physical in 0..999_999_999_999_999L) { "invalid HLC physical: $physical" }
        require(counter in 0..999_999) { "invalid HLC counter: $counter" }
        require(nodeId.isNotEmpty() && !nodeId.contains(':')) { "invalid HLC nodeId: $nodeId" }
        return physical.toString().padStart(15, '0') + ":" + counter.toString().padStart(6, '0') + ":" + nodeId
    }

    fun parseHlc(hlc: String): Hlc {
        val match = HLC_PATTERN.matchEntire(hlc) ?: throw IllegalArgumentException("invalid HLC: $hlc")
        return Hlc(match.groupValues[1].toLong(), match.groupValues[2].toInt(), match.groupValues[3])
    }

    /** HLC 物理毫秒 → ISO 时间戳；展示与规范化 JSON 共用同一规则。 */
    fun tsForHlc(hlc: String): String =
        java.time.Instant
            .ofEpochMilli(parseHlc(hlc).physical)
            .toString()

    fun compareHlc(
        a: String,
        b: String,
    ): Int {
        val left = parseHlc(a)
        val right = parseHlc(b)
        if (left.physical != right.physical) return if (left.physical < right.physical) -1 else 1
        if (left.counter != right.counter) return if (left.counter < right.counter) -1 else 1
        return compareStrings(left.node, right.node)
    }

    /** 全序：HLC → sourceNode → id。 */
    fun compareMessages(
        a: PaMessage,
        b: PaMessage,
    ): Int {
        val byHlc = compareHlc(a.hlc, b.hlc)
        if (byHlc != 0) return byHlc
        val byNode = compareStrings(a.sourceNode, b.sourceNode)
        if (byNode != 0) return byNode
        return compareStrings(a.id, b.id)
    }

    fun validate(message: PaMessage): List<String> {
        val errors = mutableListOf<String>()
        if (!message.id.startsWith("pm_") || message.id.length <= 3) errors += "id must be a pm_ prefixed ID"
        if (!message.paId.startsWith("pa_") || message.paId.length <= 3) errors += "paId must be a pa_ prefixed ID"
        if (!message.sourceNode.startsWith("dev_") || message.sourceNode.length <= 4) {
            errors += "sourceNode must be a dev_ prefixed ID"
        }
        if (message.role !in ROLES) errors += "role must be one of ${ROLES.joinToString(", ")}"
        if (message.role == "user" && message.content.isBlank()) errors += "user message content must not be empty"
        message.replyTo?.let { reply ->
            if (!reply.startsWith("pm_") || reply.length <= 3) errors += "replyTo must be null or a pm_ ID"
            if (reply == message.id) errors += "replyTo must not reference the message itself"
        }
        if (message.seq < 1) errors += "seq must be a positive integer"
        runCatching { parseHlc(message.hlc) }
            .onSuccess { if (it.node != message.sourceNode) errors += "hlc node must equal sourceNode" }
            .onFailure { errors += it.message ?: "invalid HLC" }
        if (message.origin != null && message.origin !in ORIGINS) {
            errors += "origin must be one of ${ORIGINS.joinToString(", ")}"
        }
        return errors
    }
}

/** PA 消息（canonical 形状）。附件用 [Attachment] 保持与 Node/Rust 相同的字段名。 */
data class PaMessage(
    val schemaVersion: Int = PaCanonical.SCHEMA_VERSION,
    val id: String,
    val paId: String,
    val sourceNode: String,
    val role: String,
    val content: String,
    val attachments: List<Attachment> = emptyList(),
    val replyTo: String? = null,
    val seq: Int,
    val ts: String? = null,
    val hlc: String,
    val origin: String? = "local",
) {
    data class Attachment(
        val artifactId: String,
        val name: String,
        val mimeType: String,
        val size: Long,
    )
}

/**
 * 旧格式 → canonical 映射（S2-0103）。Android 历史数据只有
 * `profileId / text / createdAt / sourceNodeId`（旧 CodaBot 存储），这里统一映射，
 * 不允许调用点自己补字段或另写排序。
 */
object PaCompat {
    data class Mapped(
        val message: PaMessage,
        val legacy: String,
    )

    fun detect(message: Map<String, Any?>): String =
        when {
            message.containsKey("profileId") || message.containsKey("sourceNodeId") -> "core"
            message.containsKey("author") || message.containsKey("lamport") -> "sync"
            message.containsKey("paId") && message.containsKey("sourceNode") -> "canonical"
            else -> "unknown"
        }

    /** ISO 时间戳 → 毫秒；解析失败按 0 处理（与 Node `Date.parse` 的降级行为一致）。 */
    private fun parseInstantMillis(value: Any?): Long {
        val text = value as? String ?: return 0L
        return runCatching {
            java.time.Instant
                .parse(text)
                .toEpochMilli()
        }.getOrDefault(0L)
    }

    fun toCanonical(
        message: Map<String, Any?>,
        defaultRole: String = "user",
        defaultNode: String = "dev_unknown",
    ): Mapped {
        val shape = detect(message)
        val sourceNode = (message["sourceNode"] ?: message["sourceNodeId"] ?: message["author"] ?: defaultNode) as String
        val content = (message["content"] ?: message["text"] ?: "") as String
        // HLC 归一：canonical 已有则沿用；旧 lamport 当物理毫秒；只有墙钟时用 ts/createdAt。
        val hlc =
            message["hlc"] as? String ?: run {
                val lamport = (message["lamport"] as? Number)?.toLong()
                val physical = lamport ?: parseInstantMillis(message["ts"] ?: message["createdAt"])
                PaCanonical.formatHlc(physical, 0, sourceNode)
            }
        val mapped =
            PaMessage(
                id = message["id"] as? String ?: throw IllegalArgumentException("PA message requires id"),
                paId = (message["paId"] ?: message["profileId"] ?: "") as String,
                sourceNode = sourceNode,
                role = (message["role"] as? String) ?: defaultRole,
                content = content,
                replyTo = message["replyTo"] as? String,
                seq = (message["seq"] as? Number)?.toInt() ?: 1,
                ts = (message["ts"] ?: message["createdAt"]) as? String,
                hlc = hlc,
                origin = (message["origin"] as? String) ?: "migration",
            )
        return Mapped(mapped, shape)
    }
}
