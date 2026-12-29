package com.coda.mobileui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.coda.mobileui.core.CodaExtras
import org.json.JSONObject

/** 数字项允许暂时只输入符号、小数点或指数前缀，但保存时必须是完整的有限数。 */
private val partialNumber = Regex("""[+-]?\.?|[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)[eE][+-]?""")

private fun pluginNumber(text: String): Number? {
    text.toLongOrNull()?.let { return it }
    // 限定十进制，避免 Double 解析器接受 NaN、Infinity、十六进制或类型后缀。
    val decimal = text.toBigDecimalOrNull() ?: return null
    val number = decimal.toDouble()
    // JSONObject.put 不接受无穷大；过小的非零值也不能静默写成 0。
    return number.takeIf { it.isFinite() && (it != 0.0 || decimal.signum() == 0) }
}

internal class PluginOptionState(
    val option: CodaExtras.PluginConfigOption,
) {
    var text by mutableStateOf(CodaExtras.anyToText(option.current ?: option.default))
        private set
    var checked by mutableStateOf((option.current as? Boolean) ?: (option.default as? Boolean) ?: false)
    var numberError by mutableStateOf(false)
        private set

    fun edit(value: String) {
        if (option.type == "number") {
            val raw = value.trim()
            numberError = !partialNumber.matches(raw) && pluginNumber(raw) == null
            if (numberError) return
        }
        text = value
    }

    /** 当前值和默认值不经过 edit；保存前独立校验，失败时整次配置都不提交。 */
    fun writeTo(
        options: JSONObject,
        clear: MutableList<String>,
    ): Boolean {
        if (numberError) return false
        val raw = text.trim()
        when {
            option.type == "boolean" -> options.put(option.key, checked)
            raw.isEmpty() -> if (option.current != null) clear += option.key
            option.type == "number" -> {
                val number = pluginNumber(raw)
                if (number == null) {
                    numberError = true
                    return false
                }
                options.put(option.key, number)
            }
            else -> options.put(option.key, raw)
        }
        return true
    }
}
