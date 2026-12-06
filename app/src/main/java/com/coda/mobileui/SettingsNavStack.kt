package com.coda.mobileui

/**
 * 设置二级页的返回栈（#612）。
 *
 * 原来 goBack() 里硬编码了「providers_kind 回 providers」这一条，
 * 其他页内前进（Coda Bot → 供应商列表等）没有来源记录，返回时直接 finish 整个设置页。
 * 这里只负责「当前在哪一层、退回哪一层」，不碰 View，可以直接单测。
 *
 * 栈底是进入设置时的初始页，它不算历史：在栈底按返回就是退出设置。
 */
internal class SettingsNavStack(
    root: String,
) {
    init {
        // root 与 push 的页名同等约束（OCR medium）：空串或含 SEP 的 root 经
        // encode→decode 会丢根或被拆成两层，restore 出与保存时不一致的栈。
        // 构造入口 fail-fast，别让非法 root 绕过 push 的校验。
        require(isValidPage(root)) { "invalid root page: $root" }
    }

    private val pages = ArrayDeque<String>().apply { addLast(root) }

    val current: String get() = pages.last()

    /** 已经在初始页：再返回就该退出整个设置。 */
    val atRoot: Boolean get() = pages.size <= 1

    /** 前进一层。同页重入不记历史，免得造出一层假的返回目标。 */
    fun push(page: String) {
        // 页名必须是合法的可持久化片段（OCR medium）：空串或含分隔符的页名
        // 经 encode/decode 会丢段或被拆开，restore 出与保存时不一致的层级。
        if (!isValidPage(page)) return
        if (page == current) return
        pages.addLast(page)
    }


    /** 退回上一层并返回它；已在栈底时返回 null，表示调用方应当 finish。 */
    fun pop(): String? {
        if (atRoot) return null
        pages.removeLast()
        return current
    }

    /** 完整层级，用于旋转/重建后恢复。 */
    fun trail(): List<String> = pages.toList()

    companion object {
        private const val SEP = "\u0000"

        /** 合法页名：非空且不含分隔符，否则 encode→decode 无法无损往返（OCR medium）。 */
        private fun isValidPage(page: String): Boolean = page.isNotEmpty() && !page.contains(SEP)

        fun restore(
            trail: List<String>,
            fallback: String,
        ): SettingsNavStack {
            val clean = mutableListOf<String>()
            // 与 push / encode 同一防线（OCR medium）：非法页名在这里丢弃，
            // 而不是绕过 push 的校验混进栈里，restore 出与保存时不一致的层级。
            trail.forEach { if (isValidPage(it) && clean.lastOrNull() != it) clean.add(it) }
            if (clean.isEmpty()) return SettingsNavStack(fallback)
            val nav = SettingsNavStack(clean.first())
            clean.drop(1).forEach { nav.push(it) }
            return nav
        }

        /**
         * 序列化完整层级。非法页名（空串 / 含分隔符）会被丢掉而不是写成空段：
         * 否则 decode 会静默丢弃或按 SEP 拆开，restore 出与保存时不一致的栈（OCR medium）。
         */
        fun encode(trail: List<String>): String = trail.filter { isValidPage(it) }.joinToString(SEP)

        fun decode(raw: String?): List<String> = if (raw.isNullOrEmpty()) emptyList() else raw.split(SEP).filter { it.isNotEmpty() }
    }
}

/**
 * GitHub 设备码轮询的一步判定（#608）。
 *
 * slow_down 之前只加大间隔、不消耗 attempts，导致「正在等待授权」可以无限轮询，
 * 绕过 expiresIn 的超时限制。同时网络回调返回时页面可能已销毁，
 * 需要一个显式的存活判定来决定还能不能把 Runnable 挂回 Handler。
 *
 * 状态不再用裸字符串比较（OCR medium）：[GitHubStatus] 显式建模协议里的
 * ok / pending / slow_down / expired / denied / error，retryable 只在这一处定义；
 * 判定结果也不再是两个布尔，而是四选一的显式结果，调用方用 when 就能区分
 * 「继续排下一次 / 页面已销毁 / 配额耗尽 / 终态失败」，不会把取消误报成超时。
 */
internal enum class GitHubStatus(
    val raw: String,
    val retryable: Boolean,
) {
    OK("ok", false),
    PENDING("pending", true),
    SLOW_DOWN("slow_down", true),
    EXPIRED("expired", false),
    DENIED("denied", false),
    ERROR("error", false),
    UNKNOWN("", false),
    ;

    companion object {
        /** 协议外的状态一律按 UNKNOWN 处理：宁可不轮询，也不能静默继续。 */
        fun of(raw: String): GitHubStatus = entries.firstOrNull { it.raw == raw } ?: UNKNOWN
    }
}

/**
 * 一次轮询判定的结果。
 *
 * [attempts] / [delayMs] 是更新后的记账，调用方原样回写作为下一轮的输入；
 * schedule / timedOut 由结果类型推导而来（存量调用方与单测仍按布尔读取），
 * 真正的语义在具体子类上：Cancelled 与 Exhausted 不再共享「schedule=false」。
 */
internal sealed class GitHubPollStep {
    abstract val attempts: Int
    abstract val delayMs: Long

    /** 还可以再排下一次。 */
    data class Scheduled(
        override val attempts: Int,
        override val delayMs: Long,
    ) : GitHubPollStep()

    /** 页面已销毁或用户已取消：不再排下一次，也不算超时（不是用户看到的失败）。 */
    data class Cancelled(
        override val attempts: Int,
        override val delayMs: Long,
    ) : GitHubPollStep()

    /** 重试配额耗尽：真正的失败，调用方应按超时提示。 */
    data class Exhausted(
        override val attempts: Int,
        override val delayMs: Long,
    ) : GitHubPollStep()

    /**
     * 不可重试的终态（ok / expired / denied / error / 未知）。
     * [status] 保留解析结果（OCR medium）：调用方据此区分「授权成功」与「流程失败」，
     * 不必再拿原始 raw 字符串重复解析一遍。
     */
    data class Failed(
        val status: GitHubStatus,
        override val attempts: Int,
        override val delayMs: Long,
    ) : GitHubPollStep()

    /** 是否还能排下一次（兼容旧布尔接口）。 */
    val schedule: Boolean get() = this is Scheduled

    /** 是否按超时处理：只有配额耗尽才算，取消不算（兼容旧布尔接口）。 */
    val timedOut: Boolean get() = this is Exhausted

    companion object {
        fun of(
            status: String,
            attempts: Int,
            delayMs: Long,
            alive: Boolean,
        ): GitHubPollStep {
            val parsed = GitHubStatus.of(status)
            if (!parsed.retryable) return Failed(parsed, attempts, delayMs)
            val left = (attempts - 1).coerceAtLeast(0)
            // slow_down 要按官方建议加大间隔，否则会一直收到 slow_down（#608）。
            val nextDelay = if (parsed == GitHubStatus.SLOW_DOWN) delayMs + 5000 else delayMs
            // 页面已销毁或用户已取消：不再排下一次，也不算超时（不是用户看到的失败）。
            if (!alive) return Cancelled(left, nextDelay)
            if (left <= 0) return Exhausted(left, nextDelay)
            return Scheduled(left, nextDelay)
        }
    }
}