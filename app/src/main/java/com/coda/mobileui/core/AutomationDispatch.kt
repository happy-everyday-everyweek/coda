package com.coda.mobileui.core

import org.json.JSONObject

/** 仅通过内核 RPC 派发，不切换控制器工作区、当前会话或订阅。 */
internal class AutomationDispatch(
    private val claim: AutomationDispatchClaim,
    private val call: (String, JSONObject, (Boolean, JSONObject) -> Unit) -> Unit,
) {
    private fun field(key: String): String? = claim.row.optString(key).takeIf { it.isNotBlank() && it != "null" }

    val target = field("target_task_id") ?: field("dispatch_session_id")
    private val path = field("workspace_path") ?: requireNotNull(field("workspace_key"))
    val workspace =
        JSONObject()
            .put("workspacePath", path)
            .put("workspaceKey", field("workspace_key") ?: path)
            .put("workspaceIdentity", field("workspace_identity"))
    val model = field("model_selection")?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun send(
        sid: String,
        stillOwned: () -> Boolean,
        finish: (error: String?, rejected: Boolean) -> Unit,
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
                        finish(null, false)
                    }

                    // CommandInbox 只在 session 不驻留时给 sendText 这个拒绝码；
                    // 其他失败（包括传输失败）不得触发恢复，也不得递归重试。
                    canResume && matched && status == "rejected" && reason == "proto.sessionNotFound" -> {
                        val resume = JSONObject().put("sessionId", sid).put("workspace", workspace)
                        call("session/resume", resume) { resumed, body ->
                            when {
                                !resumed -> finish("会话恢复失败: ${errorText(body)}", false)
                                !stillOwned() -> finish("认领已失效", false)
                                else -> submit(false)
                            }
                        }
                    }

                    else -> {
                        // 重启丢弃与查询失败不能证明从未接收，禁止换新 ID 再发一次。
                        val rejected =
                            matched && (status == "rejected" || status == "failed") &&
                                reason != "fault.command.queryUnavailable" && reason != "fault.command.inputDiscardedOnRestart"
                        finish("发送失败: ${errorText(ack)}", rejected)
                    }
                }
            }
        }
        submit(target != null)
    }

    private fun errorText(body: JSONObject): String = body.optString("message").ifEmpty { body.toString().take(160) }
}
