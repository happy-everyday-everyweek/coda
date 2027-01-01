package com.coda.mobileui.core

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

enum class CancelResult { CANCELLED_NOT_SENT, ALREADY_ATTEMPTED }

/** 取消只撤销尚未交给管道的帧；已开始写入的帧绝不能按未发送重试。 */
fun interface RpcHandle {
    fun cancel(): CancelResult

    fun cancelIfUnattempted(): CancelResult = cancel()
}

/** 只有尚未尝试写入才能确认未发送；写入中断与超时都可能已经被内核接收。 */
internal enum class RpcSubmission { NOT_SENT, ATTEMPTED }

/** 仅本地传输层能产生此类型，不把线上 error 对象里的同名字段当作未发送凭据。 */
internal class RpcFailure(
    val reason: String,
    val attempted: Boolean,
) : JSONObject() {
    init {
        val message = if (attempted) "$reason（已尝试发送，结果未知）" else reason
        put("error", JSONObject().put("message", message))
        put("message", message)
        put("rpcSubmission", if (attempted) RpcSubmission.ATTEMPTED.name else RpcSubmission.NOT_SENT.name)
    }
}

/** 应答、进程退出、超时共用一次原子 remove；坏帧无法关联请求，只能由各自的超时收尾。 */
internal class PendingRpc(
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val cancel: (Runnable) -> Unit,
    private val onTimeout: ((String) -> Unit)? = null,
) {
    private class Entry(
        val callback: (Boolean, JSONObject) -> Unit,
        val timer: Runnable?,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    val keys: Set<String> get() = entries.keys

    fun isWaiting(id: String): Boolean = entries.containsKey(id)

    fun register(
        id: String,
        timeoutMs: Long?,
        callback: (Boolean, JSONObject) -> Unit,
    ) {
        if (timeoutMs == null) {
            entries[id] = Entry(callback, null)
            return
        }
        val timer =
            Runnable {
                if (onTimeout != null) onTimeout.invoke(id) else remove(id)?.invoke(false, JSONObject().put("message", "内核请求超时"))
            }
        entries[id] = Entry(callback, timer)
        postDelayed(timer, timeoutMs)
    }

    fun remove(id: String): ((Boolean, JSONObject) -> Unit)? {
        val entry = entries.remove(id) ?: return null
        entry.timer?.let(cancel)
        return entry.callback
    }
}
