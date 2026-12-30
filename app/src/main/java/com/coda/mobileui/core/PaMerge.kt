package com.coda.mobileui.core

/**
 * Canonical PA 合并（S2-0101 / S2-0104）——Kotlin 侧唯一实现。
 *
 * 与 `platform/pa/merge.mjs` 同规则，用同一份 golden fixtures 对拍：
 * - 按消息 ID 去重；同 ID 不同内容（分叉）按规范化 JSON 码点序取较小者并记冲突；
 * - 同 sourceNode + seq 的不同 ID 全部保留并报告 seq 冲突；
 * - replyTo 只解析关系：指向不存在的消息时保留并标记 orphan；
 * - 输出按 [PaCanonical.compareMessages] 全序，结果与输入顺序无关。
 */
object PaMerge {
    data class View(
        val message: PaMessage,
        val replyToResolved: Boolean?,
        val replyToMissing: Boolean,
    )

    data class SeqConflict(
        val sourceNode: String,
        val seq: Int,
        val ids: List<String>,
    )

    data class IdConflict(
        val id: String,
        val kept: String,
    )

    data class Result(
        val view: List<View>,
        val added: Int,
        val duplicates: Int,
        val nextCursor: String?,
        val seqConflicts: List<SeqConflict>,
        val idConflicts: List<IdConflict>,
        val orphans: List<String>,
        val rejectedIds: List<String?>,
    )

    fun merge(
        local: List<PaMessage>,
        incoming: List<PaMessage>,
    ): Result {
        val rejected = mutableListOf<String?>()
        val localValid = local.filter { validate(it, rejected) }
        val incomingValid = incoming.filter { validate(it, rejected) }

        val byId = LinkedHashMap<String, PaMessage>()
        val idConflicts = mutableListOf<IdConflict>()
        for (message in localValid + incomingValid) {
            val existing = byId[message.id]
            if (existing == null) {
                byId[message.id] = message
                continue
            }
            if (canonicalJson(existing) == canonicalJson(message)) continue
            if (canonicalJson(message) < canonicalJson(existing)) byId[message.id] = message
            idConflicts += IdConflict(message.id, message.id)
        }

        val messages = byId.values.sortedWith { a, b -> PaCanonical.compareMessages(a, b) }
        val known = messages.map { it.id }.toSet()
        val view =
            messages.map { message ->
                View(
                    message = message,
                    replyToResolved = message.replyTo?.let { it in known },
                    replyToMissing = message.replyTo?.let { it !in known } ?: false,
                )
            }

        val localIds = localValid.map { it.id }.toSet()
        val addedIds = incomingValid.map { it.id }.filter { it !in localIds }.distinct()
        val duplicates = incomingValid.size - addedIds.size

        val seqConflicts =
            messages
                .groupBy { it.sourceNode to it.seq }
                .mapNotNull { (key, group) ->
                    val ids = group.map { it.id }.distinct().sorted()
                    if (ids.size > 1) SeqConflict(key.first, key.second, ids) else null
                }.sortedWith { a, b ->
                    PaCanonical.compareStrings(a.sourceNode, b.sourceNode).takeIf { it != 0 } ?: (a.seq - b.seq)
                }

        return Result(
            view = view,
            added = addedIds.size,
            duplicates = duplicates,
            nextCursor = messages.lastOrNull()?.hlc,
            seqConflicts = seqConflicts,
            idConflicts = idConflicts,
            orphans = view.filter { it.replyToMissing }.map { it.message.id },
            rejectedIds = rejected,
        )
    }

    private fun validate(
        message: PaMessage,
        rejected: MutableList<String?>,
    ): Boolean {
        val ok = PaCanonical.validate(message).isEmpty()
        if (!ok) rejected += message.id
        return ok
    }

    /** 规范化 JSON：键按码点序、无空白，与 Node `canonicalJson` 的用途一致。 */
    fun canonicalJson(message: PaMessage): String =
        buildString {
            append("{")
            append("\"attachments\":[")
            append(
                message.attachments.joinToString(",") { attachment ->
                    "{\"artifactId\":${quote(attachment.artifactId)}" +
                        ",\"mimeType\":${quote(attachment.mimeType)}" +
                        ",\"name\":${quote(attachment.name)}" +
                        ",\"size\":${attachment.size}}"
                },
            )
            append("],\"content\":").append(quote(message.content))
            append(",\"hlc\":").append(quote(message.hlc))
            append(",\"id\":").append(quote(message.id))
            append(",\"origin\":").append(message.origin?.let { quote(it) } ?: "null")
            append(",\"paId\":").append(quote(message.paId))
            append(",\"replyTo\":").append(message.replyTo?.let { quote(it) } ?: "null")
            append(",\"role\":").append(quote(message.role))
            append(",\"schemaVersion\":").append(message.schemaVersion)
            append(",\"seq\":").append(message.seq)
            append(",\"sourceNode\":").append(quote(message.sourceNode))
            append(",\"ts\":").append(quote(message.ts ?: PaCanonical.tsForHlc(message.hlc)))
            append("}")
        }

    private fun quote(value: String): String =
        buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
                }
            }
            append('"')
        }
}
