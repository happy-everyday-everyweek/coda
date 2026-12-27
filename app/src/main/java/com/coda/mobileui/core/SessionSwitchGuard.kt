package com.coda.mobileui.core

/**
 * 会话切换的代际校验。
 *
 * 打开一个会话是异步的：订阅失败要恢复、恢复之后还要再订阅，最后才拉消息。
 * 这段期间用户可能已经点了别的会话，旧请求返回时若无条件写入，
 * 标题、消息与输入目标会分别指向不同的会话，甚至把消息发进上一个会话。
 *
 * 这里只维护一件事：每次打开都拿一个单调递增的代际号，回调只有在「仍是最新意图」时才允许落地。
 * 判断一律用「代际 + 会话」两个条件：只比会话号的话，A→B→A 之后属于旧 A 的迟到回调
 * 与重新打开的 A 无法区分，旧数据照样会落地（#857）。
 */
internal class SessionSwitchGuard {
    /** 一次打开意图（代数 + 目标会话），整体替换，避免读方看到半新半旧的字段。 */
    private data class Intent(
        val generation: Long,
        val sessionId: String?,
    )

    @Volatile
    private var current: Intent? = null

    /** 记录一次新的打开意图，返回这次意图的代际号。新对话草稿还没有 id，也要作废旧订阅。 */
    @Synchronized
    fun begin(sessionId: String?): Long {
        val next = (current?.generation ?: 0L) + 1
        current = Intent(next, sessionId)
        return next
    }

    /** 创建期间若用户已切走，不能再用迟到的 create 响应抢回打开意图。 */
    @Synchronized
    fun beginIfCurrent(
        token: Long,
        sessionId: String,
    ): Long? = if (isCurrent(token)) begin(sessionId) else null

    /** 最近一次打开意图的代际号（还没打开过是 0），给稍后要按代际校验的刷新路径带上。 */
    fun currentToken(): Long = current?.generation ?: 0L

    /** 这个代际是否仍是最新意图。旧代际的回调必须丢弃。 */
    fun isCurrent(token: Long): Boolean = token == currentToken()

    /**
     * 一次回调是否仍属于最新意图：[token] 是最新的代际，并且目标会话仍是 [sessionId]。
     *
     * 刷新路径用 [currentToken]（或 [begin] 的返回值）领到代际来问，才分得清是哪一次打开。
     * 还没打开过任何会话时一律拒绝：此时没有「当前目标」，调用方应当直接不发起刷新。
     */
    fun accepts(
        token: Long,
        sessionId: String,
    ): Boolean {
        val latest = current ?: return false
        return latest.generation == token && latest.sessionId == sessionId
    }
}
