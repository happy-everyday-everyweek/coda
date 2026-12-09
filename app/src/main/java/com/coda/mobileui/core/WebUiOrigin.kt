package com.coda.mobileui.core

import java.net.InetAddress

/**
 * Web UI 的来源（`Origin`）判定与地址规范化。
 *
 * 跨站写操作防护（`POST /api/send` 能被本机浏览器里的任意网页驱动）依赖两件事：
 * 从 `Origin` 头取出主机，以及判断这个主机是不是本机。两件事都在字符串层面出过错：
 *
 * - `java.net.URI.getHost()` 对 IPv6 字面量返回**带方括号**的 `"[::1]"`（RFC 2732 形式），
 *   而允许集合里写的是裸 `"::1"`，于是 `http://[::1]:<port>/` 页面发来的 POST 全部 403。
 * - 本机地址只收集 IPv4，IPv6 局域网来源（浏览器地址栏是 `http://[fd00::1]:<port>/`）
 *   即使不经过回环也对不上任何一项。
 *
 * 另外 IPv6 有多种等价写法（`::1` 与 `0:0:0:0:0:0:0:1`、大小写、链路本地的 zone），
 * 字符串直接比较会漏判，所以 IP 字面量一律按地址字节归一后再比。
 */
internal object WebUiOrigin {
    /** 回环主机名，已按 [canonical] 归一。IP 字面量另走地址判定，不在这里列举。 */
    private const val LOCALHOST = "localhost"

    /**
     * 去掉 IPv6 字面量的方括号并统一大小写。
     *
     * `removeSurrounding` 只在一头一尾**同时**是 `[`/`]` 时剥离，因此普通主机名
     * （含以 `[` 开头的畸形值）原样返回，不会被削掉首尾字符。
     */
    fun normalizeHost(raw: String?): String? {
        val host = raw?.trim()?.lowercase() ?: return null
        if (host.isEmpty()) return null
        return host.removeSurrounding("[", "]").ifEmpty { null }
    }

    /**
     * 主机名的可比较形式。
     *
     * IP 字面量按地址字节归一，这样 `::1`、`0:0:0:0:0:0:0:1`、`[FD00::AB]` 这些写法
     * 都能对上；链路本地的 zone（`fe80::1%wlan0`）只决定走哪张网卡，不参与地址比较，
     * 解析前去掉。非字面量（域名）只做小写。
     *
     * **绝不**把主机名交给 [InetAddress.getByName]：那个调用会走 DNS，而 `Origin` 头
     * 是请求方完全可控的字符串，`Origin: http://zz::1:8080` 这种「像 IPv6 但不是」的值
     * 会让处理线程卡在一次 DNS 查询上（实测 20 秒）。字面量先按语法严格解析，只有
     * 确实合法的地址才用 [InetAddress.getByAddress] 归一，那条路径不查 DNS。
     */
    fun canonical(raw: String?): String? {
        val host = normalizeHost(raw) ?: return null
        val literal = host.substringBefore('%')
        val bytes = parseIpv6(literal) ?: parseIpv4(literal) ?: return host
        // getByAddress 只按给定字节构造地址，不做任何名称解析。
        return runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull() ?: host
    }

    /**
     * 本机回环主机。
     *
     * IP 字面量按地址字节判回环（`::1`、`127.0.0.1` 以及它们的等价写法），域名只认
     * `localhost`——不查 DNS，所以 `localhost.` 之类的写法不会被当成回环。
     */
    fun isLoopbackHost(raw: String?): Boolean {
        val host = normalizeHost(raw) ?: return false
        if (host == LOCALHOST) return true
        val literal = host.substringBefore('%')
        val bytes = parseIpv6(literal) ?: parseIpv4(literal) ?: return false
        val address = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return false
        return address.isLoopbackAddress
    }

    /**
     * `Origin` 头是否指向本机：回环，或本机某个局域网地址。
     *
     * [locals] 用函数传入而不是列表：回环来源是最常见的情况，不该为了它枚举一遍网卡。
     * 返回 false 的一律按不可信处理（#773 fail-closed）：`Origin: null`、解析失败的
     * 头、以及域名都与本机地址对不上。
     */
    fun isLocalOrigin(
        originHeader: String?,
        locals: () -> Collection<String>,
    ): Boolean {
        val host = originHost(originHeader) ?: return false
        if (isLoopbackHost(host)) return true
        val want = canonical(host) ?: return false
        return locals().any { canonical(it) == want }
    }

    /** 从 `Origin` 头取出主机；解析失败或为空时返回 null。 */
    fun originHost(originHeader: String?): String? {
        if (originHeader.isNullOrBlank()) return null
        val host = runCatching { java.net.URI(originHeader).host }.getOrNull() ?: return null
        return normalizeHost(host)
    }

    /**
     * 把主机名写成 URL 里的 authority 形式。
     *
     * IPv6 字面量在 URL 里必须带方括号（`http://[fd00::1]:<port>/`），裸写
     * `http://fd00::1:<port>/` 会被解析成一串非法 authority，链接点不开；链路本地的
     * `%` 还要按 RFC 6874 写成 `%25`，否则同样不是合法 URL。
     */
    fun urlHost(raw: String?): String {
        val host = raw?.trim().orEmpty()
        if (host.isEmpty()) return host
        val bare = host.removeSurrounding("[", "]")
        if (!bare.contains(':')) return bare
        // 先还原成裸 zone 再统一编码：调用方传 %25 或 % 都能得到同一个结果。
        val zone = bare.replace("%25", "%").replace("%", "%25")
        return "[$zone]"
    }

    /** 严格的点分四段 IPv4；不合法返回 null。 */
    private fun parseIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, part) in parts.withIndex()) {
            // 只认规范十进制：前导零在部分解析器里被当八进制，归一后可能指向别的地址。
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            if (part.length > 1 && part[0] == '0') return null
            val v = part.toIntOrNull() ?: return null
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /**
     * 严格的 IPv6 字面量解析：支持 `::` 压缩与末尾内嵌 IPv4，不合法返回 null。
     *
     * 必须自己解析而不是交给 [InetAddress.getByName]：后者对「含冒号但语法不合法」的
     * 输入会退回 DNS 查询。这里只做纯语法判断，任何不合规写法一律判成非字面量。
     */
    private fun parseIpv6(raw: String): ByteArray? {
        if (!raw.contains(':')) return null
        if (!raw.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) return null
        var text = raw
        var tail4: ByteArray? = null
        if (text.contains('.')) {
            val cut = text.lastIndexOf(':')
            if (cut < 0) return null
            tail4 = parseIpv4(text.substring(cut + 1)) ?: return null
            text = text.substring(0, cut)
        }
        val firstCompress = text.indexOf("::")
        if (firstCompress >= 0 && text.indexOf("::", firstCompress + 1) >= 0) return null
        val headText: String
        val tailText: String
        if (firstCompress >= 0) {
            headText = text.substring(0, firstCompress)
            tailText = text.substring(firstCompress + 2)
        } else {
            headText = text
            tailText = ""
        }
        val head = groups(headText) ?: return null
        val tail = groups(tailText) ?: return null
        val fixed = head.size + tail.size
        val compress = firstCompress >= 0
        // 内嵌 IPv4 占最后两组。
        val reserved = if (tail4 != null) 2 else 0
        val free = 8 - fixed - reserved
        // 没有 "::" 时必须正好填满；有 "::" 时至少要压缩掉一组。
        if (if (compress) free < 1 else free != 0) return null
        val out = ByteArray(16)
        var at = 0
        for (g in head) {
            out[at++] = (g shr 8).toByte()
            out[at++] = g.toByte()
        }
        at += free * 2
        for (g in tail) {
            out[at++] = (g shr 8).toByte()
            out[at++] = g.toByte()
        }
        if (tail4 != null) {
            for (b in tail4) out[at++] = b
        }
        return out
    }

    /** 解析一段以 `:` 分隔的 16 位组；空段（首尾或中间的空）视为不合法。 */
    private fun groups(text: String): List<Int>? {
        if (text.isEmpty()) return emptyList()
        return text.split(':').map { part ->
            if (part.isEmpty() || part.length > 4 || !part.all { it.isDigit() || it in 'a'..'f' }) {
                return null
            }
            part.toInt(16)
        }
    }
}
