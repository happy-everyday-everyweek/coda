package com.coda.mobileui.core

/**
 * 更新的信任边界。
 *
 * 两条规则：
 * 清单元数据只能从官方域名取，镜像只能用来搬 APK 大文件；
 * 安装前必须比对签名证书指纹，签名不一致就不装。
 *
 * 原因是 manifest 与 sha256 同源就不可信：镜像可以同时改写 apkUrl、sha256 与 versionCode，
 * 客户端「校验自洽」照样通过。签名指纹是最后一道防线，它不来自网络。
 */
internal object UpdateTrust {
    /** 允许提供清单元数据的域名；其余一律只能用于下载已经带可信摘要的大文件。 */
    private val MANIFEST_HOSTS = setOf("github.com", "api.github.com", "raw.githubusercontent.com")

    /**
     * https 的默认端口。
     *
     * 清单只走官方域名，官方地址从不带端口（`URI.port` 为 -1）或显式写 443；
     * `:8443` 这类非默认端口指向的是另一台监听者，域名再像也不能算同一个源。
     */
    private const val HTTPS_PORT = 443

    /** 这个 URL 是否允许作为清单来源。 */
    fun trustedManifestUrl(url: String): Boolean {
        val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        // 明文 http 一律拒绝：中间人可以随意改写内容。
        if (parsed.scheme?.lowercase() != "https") return false
        // userInfo（`user@host`、`user:pass@host`，包括空串的 `https://@host/`）一律拒绝：
        // 它会把凭据写进日志与错误信息，也会让「用户看到的主机」和实际连接的主机不一致。
        // 该字段的语义完全由客户端解释，清单来源用不到它。
        if (parsed.userInfo != null) return false
        // 端口只允许默认端口：scheme 已限定 https，默认即 443，显式写 443 等价放行。
        // 其余端口（如 8443）指向同一域名下的另一台服务，不是我们信任的源。
        if (parsed.port != -1 && parsed.port != HTTPS_PORT) return false
        return parsed.host?.lowercase() in MANIFEST_HOSTS
    }

    /** 规范化指纹：去掉冒号与空白、统一大写；不是 64 位十六进制时返回 null。 */
    fun normalizeFingerprint(raw: String?): String? {
        val text = raw?.filterNot { it == ':' || it.isWhitespace() }?.uppercase().orEmpty()
        if (text.length != 64) return null
        return text.takeIf { value -> value.all { it in '0'..'9' || it in 'A'..'F' } }
    }

    /**
     * 待安装包的签名者是否与期望一致。
     *
     * 期望为空时返回 false：没配指纹就不该悄悄放行，否则这道防线等于不存在。
     */
    fun signerMatches(
        expected: String?,
        actual: String?,
    ): Boolean {
        val want = normalizeFingerprint(expected) ?: return false
        val got = normalizeFingerprint(actual) ?: return false
        return want == got
    }
}
