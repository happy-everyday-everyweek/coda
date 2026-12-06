package com.coda.mobileui.core

import org.json.JSONObject

/**
 * 网关配置的文本处理：日志脱敏与 bootstrap 临时端口。
 *
 * 从 WorkBuddyGateway 抽出来的纯函数层，不碰 Context / 进程 / 网络，
 * 这样「日志有没有漏凭证」「bootstrap 会不会抢真实端口」可以单测断言，而不是靠真机复现。
 */
object GatewayConfigText {
    /**
     * 需要脱敏的字段名判据。
     *
     * 用「整段名匹配」而不是 contains("key")：monkey、keyboard_layout 这类字段名里也有 key，
     * 按子串打码会把正常配置也糊掉，反而降低日志的排障价值。
     */
    private fun isSecretName(name: String): Boolean {
        // 归一化（OCR #820）：先去掉缩进空白和列表符，`\ttoken = ...`、`- token: ...`
        // 这类写法同样要命中；再拆 camelCase（顺序反了分不出词界）、连字符转
        // 下划线；secret-key / api-keys / apiKey / accessToken 都要能命中。
        // 复数只剥一个尾部 s。
        val f =
            name
                .trim()
                .removePrefix("-")
                .trim()
                .trim('"', '\'', ' ')
                .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
                .lowercase()
                .replace('-', '_')
        val bare = f.removeSuffix("s")
        return listOf(f, bare).any { n ->
            // 整名等于 key/keys 也要命中：网关配置里 `"key": "sk-..."` 很常见，
            // 整段匹配不会误伤 monkey / keyboard_layout。
            n == "token" || n == "secret" || n == "password" || n == "authorization" || n == "key" ||
                n.endsWith("_key") || n.endsWith("_token") || n.endsWith("_secret") || n.endsWith("_password")
        }
    }

    /**
     * JSON 形式：只把命中字段的值替换掉，其余字节原样保留。
     *
     * 刻意不走 JSONObject.toString()：它会重排键顺序、改写空白，
     * 让「没有凭证的配置」在日志里也变成另一副样子，反而不利于比对。
     */
    private fun redactJson(text: String): String? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        // 嵌套对象/数组里的凭证同样要脱敏（OCR #820）：配置形状由上游二进制
        // 生成，secret 完全可能在二层三层。递归收集全部命中键名。
        val secrets = LinkedHashSet<String>()
        fun collect(obj: JSONObject) {
            for (k in obj.keys()) {
                if (isSecretName(k)) secrets.add(k)
                when (val v = obj.opt(k)) {
                    is JSONObject -> collect(v)
                    is org.json.JSONArray ->
                        for (i in 0 until v.length()) {
                            (v.opt(i) as? JSONObject)?.let { collect(it) }
                        }
                }
            }
        }
        collect(root)
        if (secrets.isEmpty()) return text
        var out = text
        for (key in secrets) {
            // 只替换这个键后面紧跟的那一个值，避免把文中同名字符串一起打码。
            // org.json 是宽松的：键/值可能用单引号甚至完全不加引号（{api_key: sk-1}），
            // 这些写法同样要替换；两侧加边界，避免把 monkey 里的 key 认成同名键。
            val k = Regex.escape(key)
            val pattern =
                Regex(
                    "(?<![\\w-])([\"']?$k[\"']?\\s*:\\s*)" +
                        "(\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|[^,}\\s]+)",
                )
            val next = pattern.replace(out) { m -> m.groupValues[1] + "\"***\"" }
            // 一个都没命中说明文本写法超出上面的覆盖范围：用按行脱敏兜底，
            // 不能把含凭证的原文原样返回（已替换的部分保留，只补漏）。
            if (next == out) return redactLines(out)
            out = next
        }
        return out
    }

    /**
     * 逐行形式：处理 `api_key = "..."` 这类非 JSON 写法。
     *
     * 只替换分隔符右侧的值，字段名与缩进保留，日志仍能看出配置结构。
     */
    private fun redactLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val idx = line.indexOfFirst { it == '=' || it == ':' }
            if (idx <= 0) return@joinToString line
            val name = line.substring(0, idx)
            if (!isSecretName(name)) return@joinToString line
            val indent = name.takeWhile { it == ' ' || it == '\t' }
            val bare = name.trim()
            "$indent$bare${line[idx]} ***"
        }

    /** 把配置里的凭证字段替换成 ***，用于写日志。非 JSON 也能处理。 */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{")) {
            redactJson(text)?.let { return it }
        }
        return redactLines(text)
    }

    /** 先脱敏再截断：顺序反了会把半个凭证留在日志里。 */
    fun preview(
        text: String,
        limit: Int,
    ): String = redact(text).take(limit)

    /** bootstrap 的候选端口：远离默认段，且不是 DEFAULT_PORT 的 +1/+2 候选。 */
    private const val BOOTSTRAP_PORT = 45999

    /**
     * bootstrap 用的临时端口：必须与真实网关端口不同（#428）。
     *
     * 候选值是常量且恒小于 65535，撞上时直接退到 +1 即可，不需要再判上限。
     */
    fun bootstrapPort(gatewayPort: Int): Int {
        if (BOOTSTRAP_PORT != gatewayPort) return BOOTSTRAP_PORT
        // 真实端口恰好等于候选值时退到相邻端口，仍然保证不相等且在合法范围内。
        return BOOTSTRAP_PORT + 1
    }

    /**
     * 把 listen 写进 bootstrap 配置。
     *
     * 只传 `-config <tmp>` 不足以指定端口：程序会用自带默认端口，可能撞上真实网关。
     * 解析不了就原样返回，让调用方按「未能生成配置」处理，而不是写坏文件。
     * 解析通过后也只做文本级替换：整份 `JSONObject.toString()` 会重新序列化所有数值
     * （1e9 变成 1000000000.0，超过 2^53 的整数丢精度），其余字节必须原样保留。
     */
    fun seedListen(
        text: String,
        port: Int,
    ): String {
        val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return text
        val value = "127.0.0.1:$port"
        if (parsed.has("listen")) {
            replaceTopLevelValue(text, "listen", value)?.let { return it }
        }
        // 顶层没有 listen（或写法超出识别范围）时补一条，保证临时端口一定落地。
        return appendTopLevelValue(text, "listen", value)
    }

    /** 跳过从 start（引号位置）开始的 JSON 字符串，返回收尾引号之后的下标。 */
    private fun skipJsonString(
        text: String,
        start: Int,
    ): Int {
        val quote = text[start]
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return text.length
    }

    /** 返回从 start 开始的值（字符串/对象/数组/裸值）结束后的下标。 */
    private fun skipJsonValue(
        text: String,
        start: Int,
    ): Int {
        when (text[start]) {
            '"', '\'' -> {
                return skipJsonString(text, start)
            }

            '{', '[' -> {
                var depth = 0
                var i = start
                while (i < text.length) {
                    when (text[i]) {
                        '"', '\'' -> {
                            i = skipJsonString(text, i)
                        }

                        '{', '[' -> {
                            depth++
                            i++
                        }

                        '}', ']' -> {
                            depth--
                            i++
                            if (depth == 0) return i
                        }

                        else -> {
                            i++
                        }
                    }
                }
                return text.length
            }

            else -> {
                var end = start + 1
                while (end < text.length &&
                    text[end] != ',' &&
                    text[end] != '}' &&
                    text[end] != ']' &&
                    !text[end].isWhitespace()
                ) {
                    end++
                }
                return end
            }
        }
    }

    /**
     * 顶层对象里 key 对应值（不含前导空白）的字符区间；找不到返回 null。
     *
     * 逐字符扫描而不是全文正则：嵌套对象里的同名键、字符串值里出现的
     * `listen:` 都不能当成真正的 listen 字段。
     */
    private fun topLevelValueRange(
        text: String,
        key: String,
    ): IntRange? {
        var depth = 0
        var pendingKey: String? = null
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '"', '\'' -> {
                    val next = skipJsonString(text, i)
                    // 第一层里的字符串不是键就是值，紧跟冒号的那个才是键。
                    pendingKey = if (depth == 1 && next > i + 1) text.substring(i + 1, next - 1) else null
                    i = next
                }

                '{', '[' -> {
                    depth++
                    pendingKey = null
                    i++
                }

                '}', ']' -> {
                    depth--
                    pendingKey = null
                    i++
                }

                ',' -> {
                    pendingKey = null
                    i++
                }

                ':' -> {
                    // 键可能带引号（上面已记到 pendingKey），也可能像 {listen: ...}
                    // 一样完全裸写，两种都要能认出字段名。
                    if (depth == 1) {
                        val found = pendingKey ?: bareKeyBefore(text, i)
                        if (found == key) {
                            var start = i + 1
                            while (start < text.length && text[start].isWhitespace()) start++
                            if (start < text.length) return start..(skipJsonValue(text, start) - 1)
                        }
                    }
                    pendingKey = null
                    i++
                }

                else -> {
                    i++
                }
            }
        }
        return null
    }

    /** 冒号左边紧邻的裸键（无引号）；没有则返回 null。 */
    private fun bareKeyBefore(
        text: String,
        colon: Int,
    ): String? {
        var end = colon
        while (end > 0 && text[end - 1].isWhitespace()) end--
        var start = end
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_' || text[start - 1] == '-')) {
            start--
        }
        return if (start < end) text.substring(start, end) else null
    }

    /** 只替换顶层 key 的值；找不到该键返回 null。 */
    private fun replaceTopLevelValue(
        text: String,
        key: String,
        value: String,
    ): String? {
        val range = topLevelValueRange(text, key) ?: return null
        return text.substring(0, range.first) + "\"" + value + "\"" + text.substring(range.last + 1)
    }

    /** 在顶层对象收尾的 `}` 前补一条键值；对象之外的字节与结尾空白保持原样。 */
    private fun appendTopLevelValue(
        text: String,
        key: String,
        value: String,
    ): String {
        val end = text.trimEnd()
        val close = end.lastIndexOf('}')
        if (close < 0) return text
        val head = end.substring(0, close).trimEnd()
        val sep = if (head.endsWith("{")) "" else ","
        return head + sep + "\n  \"" + key + "\": \"" + value + "\"\n" +
            end.substring(close) + text.substring(end.length)
    }
}