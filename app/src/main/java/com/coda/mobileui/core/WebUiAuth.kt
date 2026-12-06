package com.coda.mobileui.core

/**
 * Web UI 的访问凭据校验。
 *
 * 这个服务绑定全部网卡：同一局域网里任何设备都能访问 `/api/state`（完整会话）与
 * `/api/send`（驱动 agent 执行工具）。所以每个请求都必须带凭据，凭据三选一：
 * `Authorization: Bearer`、查询参数 `?token=`、或首次访问后下发的 cookie。
 */
internal object WebUiAuth {
    /** 下发到浏览器的 cookie 名。 */
    const val COOKIE_NAME = "coda_webui"

    /** 首次访问时用来换 cookie 的查询参数。 */
    const val QUERY = "token"

    /**
     * 常量时间比较。
     *
     * 先把两边各摘要成定长（SHA-256）再用 [MessageDigest.isEqual] 比较：
     * 既不因长度不同提前返回（长度本身也是可探测的信号），也不泄漏凭据长度。
     * 旧实现的 `expected.length != provided.length` 早退正是这类可观测信号。
     */
    fun matches(
        expected: String,
        provided: String?,
    ): Boolean {
        if (expected.isEmpty() || provided.isNullOrEmpty()) return false
        // 空入参之外没有数据依赖的提前返回：长度差异也走完整的摘要比较。
        val a =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(expected.toByteArray())
        val b =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(provided.toByteArray())
        return java.security.MessageDigest.isEqual(a, b)
    }

    /** 从 Cookie 请求头里取指定名字的值。 */
    fun cookie(
        header: String?,
        name: String,
    ): String? {
        if (header.isNullOrBlank()) return null
        return header
            .split(';')
            .mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
            }.firstOrNull { it.first == name }
            ?.second
            ?.takeIf { it.isNotEmpty() }
    }

    /** 三个来源任一命中即视为已授权。 */
    fun authorized(
        expected: String,
        authorization: String?,
        queryToken: String?,
        cookieHeader: String?,
    ): Boolean {
        val bearer =
            authorization
                ?.trim()
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring("Bearer ".length)
                ?.trim()
        return matches(expected, bearer) ||
            matches(expected, queryToken) ||
            matches(expected, cookie(cookieHeader, COOKIE_NAME))
    }
}
