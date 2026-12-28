package com.coda.mobileui

import com.coda.mobileui.core.AppLog
import org.json.JSONObject

/** MainActivity 在主线程接管的交互请求。退出动画期间也由本实例负责，不能只清暂缓队列。 */
internal class SheetRequests(
    private val denyPermission: (Any, JSONObject) -> Unit,
    private val respond: (Any, JSONObject) -> Unit,
) {
    // 每次展示都是一个新凭据（按引用比较）：继续处理后，旧页迟到的点击/关闭不再有效。
    class Request(
        val id: Any,
        val params: JSONObject,
        val question: Boolean,
    )

    private val presented = mutableMapOf<Any, Request>()
    private val deferred = linkedMapOf<Any, Request>()
    private var destroyed = false

    val deferredCount: Int get() = deferred.size

    fun receive(
        id: Any,
        params: JSONObject,
        question: Boolean,
    ): Request? {
        if (id in presented || id in deferred) return null
        val request = Request(id, params, question)
        if (destroyed) {
            decline(request)
            return null
        }
        presented[id] = request
        return request
    }

    fun defer(request: Request): Boolean {
        if (!presented.remove(request.id, request)) return false
        deferred[request.id] = request
        return true
    }

    fun resumeNext(): Request? {
        val request = deferred.values.firstOrNull() ?: return null
        deferred.remove(request.id)
        return receive(request.id, request.params, request.question)
    }

    fun answer(
        request: Request,
        response: JSONObject,
    ): Boolean {
        if (!presented.remove(request.id, request)) return false
        respond(request.id, response)
        return true
    }

    fun destroy() {
        destroyed = true
        val pending = presented.values + deferred.values
        // 先撤销所有凭据，再回调内核；不依赖 Activity 与卡片销毁的先后顺序。
        presented.clear()
        deferred.clear()
        pending.forEach(::decline)
    }

    private fun decline(request: Request) {
        runCatching {
            if (request.question) {
                respond(request.id, JSONObject().put("action", "decline"))
            } else {
                // 保留原始参数以选中正确的拒绝选项；控制器缓存仅保留最近 10 条（#744）。
                denyPermission(request.id, request.params)
            }
        }.onFailure { AppLog.w("Chat", "销毁时拒绝交互请求失败：${it.message}") }
    }
}
