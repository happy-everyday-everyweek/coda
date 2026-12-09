package com.coda.mobileui

import org.json.JSONArray

/**
 * 斜杠命令最近使用的存储编解码。
 *
 * 现行格式是 JSON 数组，旧版本用逗号拼接。旧值本身有歧义（命令名若含逗号，
 * 无法与分隔符区分），这里保证两点：
 * 1. 合法的 JSON 数组优先按 JSON 解析，含逗号的命令不会被拆开；
 * 2. 其余值按旧逗号格式读一次，解析失败时也不会把整条记录丢掉。
 *
 * 两种来源最后都走同一套 trim / 去空 / 去重 / 取前 [MAX_ITEMS] 条。
 */
internal object SlashRecentCodec {
    const val MAX_ITEMS = 5

    /**
     * 解码存储值。
     *
     * [onCorruptJson] 在原值是 JSON 数组形态却解析失败时调用，调用方用它把降级
     * 记录下来（OCR #979）：能读到损坏的 JSON 本身就是值得留痕的异常，不能静默吞掉。
     * 旧逗号格式本来就不是 JSON，不算损坏，不会触发回调（含恰好以 `[` 开头的旧命令名）。
     */
    fun decode(
        raw: String?,
        onCorruptJson: ((String) -> Unit)? = null,
    ): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val items =
            runCatching {
                val arr = JSONArray(text)
                (0 until arr.length()).map { arr.optString(it) }
            }.getOrElse {
                // 损坏的 JSON 数组必然带引号；只有 `[` 前缀却没有引号的值按旧命令名处理。
                if (text.startsWith("[") && text.contains('"')) onCorruptJson?.invoke(text)
                text.split(',')
            }
        return sanitize(items)
    }

    fun encode(items: List<String>): String {
        val arr = JSONArray()
        sanitize(items).forEach { arr.put(it) }
        return arr.toString()
    }

    private fun sanitize(items: List<String>): List<String> =
        items
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ITEMS)
}
