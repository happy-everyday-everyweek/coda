package com.coda.mobileui.core

import org.json.JSONObject

internal enum class DispatchRetry { SAME_COMMAND, NEW_COMMAND, NONE }

/** 仅通过内核 RPC 派发，不切换控制器工作区、当前会话或订阅。 */
internal class AutomationDispatch(
    private val claim: AutomationDispatchClaim,
    private val call: (String, JSONObject, (Boolean, JSONObject) -> Unit) -> Unit,
) {
    private fun field(key: String): String? = claim.row.optString(key).takeIf { it.isNotBlank() && it != "null" }

    val target = field("target_task_id") ?: field("dispatch_session_id")
    val workspace: JSONObject get() {
        val path = field("workspace_path") ?: requireNotNull(field("workspace_key"))
        return JSONObject()
            .put("workspacePath", path)
            .put("workspaceKey", field("workspace_key") ?: path)
            .put("workspaceIdentity", field("workspace_identity"))
    }
    val model = field("model_selection")?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun send(
        sid: String,
        stillOwned: () -> Boolean,
        finish: (error: String?, retry: DispatchRetry) -> Unit,
    ) {
        // 旧 session/send 仅 ACK，inputId 本身不去重。V4 CommandInbox 在执行前查
        // (sessionId, commandId) 的在途与持久化记录。不要指定 startNow 抢占用户当前轮。
        val payload =
            JSONObject()
                .put("text", claim.row.getString("prompt"))
                .put("automationId", claim.id)
                .put("modelSelection", model)
        val command =
            JSONObject()
                .put("type", "sendText")
                .put("sessionId", sid)
                .put("clientId", "android-automation")
                .put("commandId", claim.dispatchId)
                .put("issuedAt", System.currentTimeMillis())
                .put("payload", payload)

        fun submit(canResume: Boolean) {
            call("v4/command", command) { ok, ack ->
                val matched = ok && ack.optString("commandId") == claim.dispatchId
                val status = ack.optString("status")
                val reason = ack.optString("reasonCode")
                when {
                    matched && (status == "accepted" || (status == "duplicate" && reason.isEmpty())) -> {
                        finish(null, DispatchRetry.NONE)
                    }

                    // CommandInbox 只在 session 不驻留时给 sendText 这个拒绝码；
                    // 其他失败（包括传输失败）不得触发恢复，也不得递归重试。
                    canResume && matched && status == "rejected" && reason == "proto.sessionNotFound" -> {
                        // 表里的 workspace 是任务归属范围，不一定是会话创建时的覆盖目录。
                        // 只传 sessionId，由内核从持久化会话恢复目录与 workspace identity。
                        val resume = JSONObject().put("sessionId", sid)
                        call("session/resume", resume) { resumed, body ->
                            when {
                                !resumed -> finish("会话恢复失败: ${errorText(body)}", DispatchRetry.SAME_COMMAND)
                                !stillOwned() -> finish("认领已失效", DispatchRetry.SAME_COMMAND)
                                else -> submit(false)
                            }
                        }
                    }

                    // 持久化的队列取消是终态；不得换一个 commandId 重新提交用户删掉的输入。
                    matched && status == "failed" && reason == "fault.command.inputCancelled" -> {
                        finish("输入已取消: ${errorText(ack)}", DispatchRetry.NONE)
                    }

                    else -> {
                        // 重启丢弃与查询失败不能证明从未接收，禁止换新 ID 再发一次。
                        val rejected =
                            matched && (status == "rejected" || status == "failed") &&
                                reason != "fault.command.queryUnavailable" && reason != "fault.command.inputDiscardedOnRestart"
                        finish("发送失败: ${errorText(ack)}", if (rejected) DispatchRetry.NEW_COMMAND else DispatchRetry.SAME_COMMAND)
                    }
                }
            }
        }
        submit(target != null)
    }

    private fun errorText(body: JSONObject): String = body.optString("message").ifEmpty { body.toString().take(160) }
}
