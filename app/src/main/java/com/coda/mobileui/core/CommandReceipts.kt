package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 命令收据：同一个 commandId 只执行一次，重投直接返回原结果（CONTRACT §3、SPEC 11.5）。
 *
 * 第一阶段只做进程内 LRU，进程被杀后收据随内存消失，同一条命令会被当成新命令再执行一遍
 * （PR #13 审查 §2、S2-0401）。这里改为「执行前落盘 + 重启恢复」：
 *
 * - [State.STARTED]：外部 I/O 之前先写盘。进程活着时又收到同 id，说明上一轮还没回，回「忙」。
 * - [State.DONE] / [State.FAILED]：终态收据，重投回原结果，绝不再执行。
 * - [State.UNKNOWN]：上次进程在执行中死掉，副作用是否发生未知。重投不执行：先让调用方
 *   核对上游（[NodeBridge] 的 reconcile），核对不出来就回「结果未知」，禁止盲重试。
 *
 * 收据按 [ttlMs] 过期、按 [capacity] 限量，两者都会在 [begin] 时清理并落盘。
 */
class CommandReceipts(
    private val journal: CommandReceiptJournal,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * 收据状态（S2-0102）。
     *
     * canonical 状态是 `contracts/receipts.mjs` 的命令状态机
     * （accepted → dispatched → succeeded|failed|expired|superseded|unknown）；
     * 这里的名字是 Android 桥的历史叫法，只经 [canonicalName] / [fromCanonical] 转换，
     * 不得在别处再判断状态含义。
     */
    enum class State {
        STARTED,
        DONE,
        FAILED,
        UNKNOWN,
        ;

        /** canonical 名字：STARTED→dispatched，DONE→succeeded，FAILED→failed，UNKNOWN→unknown。 */
        val canonicalName: String
            get() =
                when (this) {
                    STARTED -> "dispatched"
                    DONE -> "succeeded"
                    FAILED -> "failed"
                    UNKNOWN -> "unknown"
                }

        companion object {
            /** canonical → Android 名字；`accepted` 表示「已持久化未执行」，只能对应 STARTED。 */
            fun fromCanonical(name: String?): State? =
                when (name) {
                    "accepted", "dispatched" -> STARTED
                    "succeeded" -> DONE
                    "failed", "expired", "superseded" -> FAILED
                    "unknown" -> UNKNOWN
                    else -> null
                }
        }
    }

    data class Record(
        val commandId: String,
        val method: String,
        val state: State,
        val resultJson: String? = null,
        val errorCode: Int? = null,
        val errorMessage: String? = null,
        val startedAt: Long = 0L,
        val updatedAt: Long = 0L,
    ) {
        fun result(): JSONObject? = resultJson?.let { runCatching { JSONObject(it) }.getOrNull() }

        fun toJson(): JSONObject =
            JSONObject()
                .put("commandId", commandId)
                .put("method", method)
                .put("state", state.name)
                .put("startedAt", startedAt)
                .put("updatedAt", updatedAt)
                .apply {
                    resultJson?.let { put("result", it) }
                    errorCode?.let { put("errorCode", it) }
                    errorMessage?.let { put("errorMessage", it) }
                }

        companion object {
            fun fromJson(json: JSONObject?): Record? {
                if (json == null) return null
                val commandId = json.optString("commandId", "")
                if (commandId.isBlank()) return null
                val state =
                    runCatching { State.valueOf(json.optString("state", State.UNKNOWN.name)) }.getOrNull()
                        ?: State.UNKNOWN
                return Record(
                    commandId = commandId,
                    method = json.optString("method", ""),
                    state = state,
                    resultJson = json.optString("result", "").takeIf { it.isNotBlank() },
                    errorCode = if (json.has("errorCode")) json.optInt("errorCode") else null,
                    errorMessage = json.optString("errorMessage", "").takeIf { it.isNotBlank() },
                    startedAt = json.optLong("startedAt", 0L),
                    updatedAt = json.optLong("updatedAt", 0L),
                )
            }
        }
    }

    private fun newEntries(): LinkedHashMap<String, Record> =
        object : LinkedHashMap<String, Record>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Record>): Boolean = size > capacity
        }

    private var entries = newEntries()

    init {
        require(capacity > 0) { "Command receipt capacity must be positive" }
        restore()
    }

    /** 启动时把落盘收据读回来；上次没收尾的 STARTED 一律降级为 UNKNOWN。 */
    private fun restore() {
        val loaded = journal.load()
        if (loaded.isEmpty()) return
        val now = clock()
        var changed = false
        for (record in loaded) {
            if (record.commandId.isBlank()) {
                changed = true
                continue
            }
            if (expired(record, now)) {
                changed = true
                continue
            }
            if (record.state == State.STARTED) {
                // 能在构造期读到 STARTED，说明写它的进程已经死了：副作用未知。
                entries[record.commandId] = record.copy(state = State.UNKNOWN, updatedAt = now)
                changed = true
            } else {
                entries[record.commandId] = record
            }
        }
        if (changed) persist()
    }

    /**
     * 执行前登记。返回 null 表示这是新命令，调用方可以执行；
     * 返回非 null 表示已有记录（终态/进行中/未知），调用方不得再执行。
     * 写盘失败抛出 [IOException]，不得执行；同一 id 可重新登记。
     */
    @Synchronized
    fun begin(
        commandId: String,
        method: String,
    ): Record? {
        if (commandId.isBlank()) return null
        prune()
        entries[commandId]?.let { return it }
        val now = clock()
        // 写成功才发布新快照：失败时既不能留下幽灵 STARTED，也不能淘汰原有的 LRU 收据。
        val next = newEntries()
        next.putAll(entries)
        next[commandId] = Record(commandId = commandId, method = method, state = State.STARTED, startedAt = now, updatedAt = now)
        if (!persist(next)) throw IOException("Cannot persist STARTED command receipt")
        entries = next
        return null
    }

    @Synchronized
    fun get(commandId: String): Record? {
        if (commandId.isBlank()) return null
        prune()
        return entries[commandId]
    }

    @Synchronized
    fun complete(
        commandId: String,
        result: JSONObject,
    ): Boolean =
        update(commandId) {
            it.copy(
                state = State.DONE,
                resultJson = result.toString(),
                errorCode = null,
                errorMessage = null,
                updatedAt = clock(),
            )
        }

    @Synchronized
    fun fail(
        commandId: String,
        code: Int,
        message: String,
    ): Boolean =
        update(commandId) {
            it.copy(
                state = State.FAILED,
                resultJson = null,
                errorCode = code,
                errorMessage = message,
                updatedAt = clock(),
            )
        }

    /** 上游核对成功：把 UNKNOWN 收敛成终态，之后的重投直接回原结果。 */
    @Synchronized
    fun reconcile(
        commandId: String,
        result: JSONObject,
    ) = complete(commandId, result)

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        if (!persist(emptyMap())) throw IOException("Cannot clear command receipts")
        entries.clear()
    }

    private fun update(
        commandId: String,
        transform: (Record) -> Record,
    ): Boolean {
        val current = entries[commandId] ?: return false
        entries[commandId] = transform(current)
        if (persist()) return true
        // 外部 I/O 可能已发生。不能假报终态，也不能删除收据让重投再次执行。
        entries[commandId] = current.copy(state = State.UNKNOWN)
        return false
    }

    private fun expired(
        record: Record,
        now: Long,
    ): Boolean = ttlMs > 0 && now - record.updatedAt > ttlMs

    private fun prune() {
        if (ttlMs <= 0) return
        val now = clock()
        val removed = entries.entries.removeAll { expired(it.value, now) }
        if (removed) persist()
    }

    private fun persist(snapshot: Map<String, Record> = entries): Boolean =
        try {
            journal.write(snapshot.values.toList())
            true
        } catch (error: Exception) {
            AppLog.w("CommandReceipts", "收据落盘失败：${error.message}")
            false
        }

    companion object {
        /** 容量按「一天内可能重投的命令数」留余量；超了淘汰最久未用的条目。 */
        const val DEFAULT_CAPACITY = 512

        /** 收据保留 7 天：够覆盖断连重试与 App 被杀重启，又不至于无限增长。 */
        const val DEFAULT_TTL_MS = 7L * 24 * 60 * 60 * 1000

        fun fromJsonArray(raw: String?): List<Record> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { Record.fromJson(array.optJSONObject(it)) }
            }.getOrElse { emptyList() }
        }

        fun toJsonArray(records: List<Record>): String {
            val array = JSONArray()
            for (record in records) array.put(record.toJson())
            return array.toString()
        }
    }
}
