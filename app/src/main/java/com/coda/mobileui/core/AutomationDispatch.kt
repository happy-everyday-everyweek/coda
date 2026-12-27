package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject

internal enum class DispatchRetry { SAME_COMMAND, NEW_COMMAND, NONE }

/** 仅通过内核 RPC 派发，不切换控制器工作区、当前会话或订阅。 */
internal class AutomationDispatch(
    private val claim: AutomationDispatchClaim,
    private val tryCall: (String, JSONObject, (Boolean, JSONObject) -> Unit) -> RpcSubmission,
) {
    private fun field(key: String): String? = claim.row.optString(key).takeIf { it.isNotBlank() && it != "null" }

    val target = field("target_task_id") ?: field("dispatch_session_id")
    val queryOnly = claim.row.optInt("enabled", 1) == 0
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
        reserveResubmit: () -> Boolean,
        finish: (error: String?, retry: DispatchRetry) -> Unit,
    ) {
        if (queryOnly) return reconcile(sid, finish)
        // 即使本次明确没有写入，重放的原键也可能已有一次丢失的 ACK。
        val unsentRetry = if (target == null || claim.row.isNull("dispatch_id")) DispatchRetry.NEW_COMMAND else DispatchRetry.SAME_COMMAND
        if (!stillOwned()) return finish("认领已失效", unsentRetry)

        fun call(
            method: String,
            params: JSONObject,
            callback: (Boolean, JSONObject) -> Unit,
        ) {
            if (tryCall(method, params, callback) == RpcSubmission.NOT_SENT) finish("核心未运行", unsentRetry)
        }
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
                    matched && accepted(ack) -> {
                        finish(null, DispatchRetry.NONE)
                    }

                    // CommandInbox 只在 session 不驻留时给 sendText 这个拒绝码；
                    // 其他失败（包括传输失败）不得触发恢复，也不得递归重试。
                    canResume && matched && status == "rejected" && reason == "proto.sessionNotFound" -> {
                        if (!stillOwned()) return@call finish("认领已失效", DispatchRetry.NEW_COMMAND)
                        // 表里的 workspace 是任务归属范围，不一定是会话创建时的覆盖目录。
                        // 只传 sessionId，由内核从持久化会话恢复目录与 workspace identity。
                        val resume = JSONObject().put("sessionId", sid)
                        call("session/resume", resume) { resumed, body ->
                            // 首次提交已明确被拒绝，恢复中止时不存在待对账的发送。
                            when {
                                !resumed -> finish("会话恢复失败: ${errorText(body)}", DispatchRetry.NEW_COMMAND)
                                !reserveResubmit() -> finish("认领已失效或已达派发上限", DispatchRetry.NEW_COMMAND)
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

    /** 已停用时只查账，不触发冷恢复或重发。unknown、坏帧和查账失败都不能证明命令未被接收。 */
    private fun reconcile(
        sid: String,
        finish: (String?, DispatchRetry) -> Unit,
    ) {
        val key = JSONObject().put("sessionId", sid).put("commandId", claim.dispatchId)
        val params = JSONObject().put("commands", JSONArray().put(key))

        fun onResult(
            ok: Boolean,
            body: JSONObject,
        ) {
            val item = body.optJSONArray("results")?.takeIf { it.length() == 1 }?.optJSONObject(0)
            val returned = item?.optJSONObject("key")
            val ack = item?.optJSONObject("result")
            if (!ok || returned?.optString("sessionId") != sid || returned.optString("commandId") != claim.dispatchId ||
                ack?.optString("commandId") != claim.dispatchId
            ) {
                finish("派发结果未确认", DispatchRetry.SAME_COMMAND)
            } else if (accepted(ack)) {
                finish(null, DispatchRetry.NONE)
            } else {
                val terminal =
                    ack.optString("status") in setOf("rejected", "failed") &&
                        ack.optString("reasonCode") != "fault.command.queryUnavailable"
                finish("派发查询: ${errorText(ack)}", if (terminal) DispatchRetry.NONE else DispatchRetry.SAME_COMMAND)
            }
        }
        if (tryCall("v4/commands/query", params, ::onResult) == RpcSubmission.NOT_SENT) {
            finish("核心未运行", DispatchRetry.SAME_COMMAND)
        }
    }

    private fun accepted(ack: JSONObject): Boolean =
        ack.optString("status") == "accepted" || (ack.optString("status") == "duplicate" && ack.optString("reasonCode").isEmpty())

    private fun errorText(body: JSONObject): String = body.optString("message").ifEmpty { body.toString().take(160) }
}
