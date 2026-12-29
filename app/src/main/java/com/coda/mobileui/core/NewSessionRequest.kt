package com.coda.mobileui.core

import org.json.JSONObject

/** 从点击发送时起固定模式与切换代际，覆盖准备目录、创建、订阅三个异步阶段。 */
internal class NewSessionRequest(
    val mode: String,
    private val guard: SessionSwitchGuard,
) {
    private val generation = guard.currentToken()

    /** create 已成功时，即使订阅失败也不能删掉内核绑定的工作区。 */
    var created = false
        private set
    var sessionId: String? = null
        private set

    fun openCreated(
        body: JSONObject,
        activeSession: () -> String?,
        open: (String, Long, (Boolean) -> Unit) -> Unit,
        done: (Boolean, String) -> Unit,
    ) {
        created = true
        val snapshot = body.optJSONObject("snapshot") ?: body
        val id = ZParse.parseSessionIdFromSnapshot(snapshot)
        if (id.isNullOrBlank()) return done(false, "新会话没有返回会话 id")
        if (id == activeSession()) return done(false, "新会话 id 与当前会话相同")
        val token = guard.beginIfCurrent(generation, id) ?: return done(false, "已切换会话")
        sessionId = id
        open(id, token) { ok ->
            // 订阅成功后通知监听器也可能触发一次新的切换，交付首条消息前再核对一次。
            if (ok && guard.accepts(token, id) && activeSession() == id) {
                done(true, "ok")
            } else {
                done(false, "未能打开新会话")
            }
        }
    }
}
