package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.util.regex.Pattern

private typealias JsonShape = (Any?) -> Boolean

private const val NUMBER = """(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?"""
private val HEX = Regex("[0-9A-Fa-f]{4}")
private val MAX_SAFE_INTEGER = BigDecimal.valueOf(9_007_199_254_740_991L)

// 先按原文检查范围和小数位，不能让 Double 把小数舍入成整数。限制超长字面量的解析开销。
private fun boundedNumber(text: String): BigDecimal? {
    if (text.length > 128) return null
    return text.toBigDecimalOrNull()?.takeIf { it.abs() <= MAX_SAFE_INTEGER }
}

private fun parseInteger(text: String): Long? = boundedNumber(text)?.takeIf { it.stripTrailingZeros().scale() <= 0 }?.toLong()

private fun safeInteger(value: Any?): Long? = (value as? Number)?.toString()?.let(::parseInteger)

/**
 * 备份边界对应内核 provider-config-file-codec 和 rule-data-schema 的个人配置（v1）。
 * 整份规则按 strict 对象解析；多余的键也会让内核丢弃整个 overlay。不能走 load 的兼容迁移，
 * 也不能用 optString / optBoolean 把错误类型转成合法值。错误消息不带字段值（可能含密钥）。
 */
internal object ProviderRestoreSchema {
    fun parse(bytes: ByteArray): JSONObject = ProviderJsonReader(bytes.decodeToString(throwOnInvalidSequence = true)).read()

    private val string: JsonShape = { it is String }
    private val id: JsonShape = { it is String && it.isNotEmpty() }
    private val nonBlank: JsonShape = { it is String && it.isNotBlank() }
    private val bool: JsonShape = { it is Boolean }
    private val positiveInt: JsonShape = { (safeInteger(it) ?: 0L) > 0 }

    private fun optional(shape: JsonShape): JsonShape = { it == null || shape(it) }

    private fun oneOf(vararg choices: String): JsonShape = { it is String && it in choices }

    private fun optionMap(variable: String): JsonShape = { it is String && OptionMapParser(it, variable).isValid() }

    // 内核 sparseShape 的字段可以缺失或显式为 null；普通 optional 只允许缺失。
    private fun obj(vararg fields: Pair<String, JsonShape>, sparse: Boolean = false): JsonShape {
        val schema = fields.toMap()
        return { value ->
            value is JSONObject && value.keys().asSequence().all { it in schema } &&
                schema.all { (key, shape) -> (sparse && value.isNull(key)) || shape(value.opt(key)) }
        }
    }

    private fun arrayOfIds(value: Any?): Boolean =
        value is JSONArray && (0 until value.length()).all { id(value.opt(it)) }

    private val url: JsonShape = { it is String && runCatching { java.net.URI(it).isAbsolute }.getOrDefault(false) }
    private val apiKey = obj(
        "type" to oneOf("api-key", "zhipu-coding-plan-api-key"),
        "apiKey" to string,
        "apiKeyManagementUrl" to url,
        sparse = true,
    )
    private val account = obj(
        "type" to oneOf("zhipu-account"),
        "accountType" to oneOf("zai", "bigmodel"),
        "mode" to oneOf("start-plan", "individual-coding-plan", "team-coding-plan", "off-peak"),
        "entitled" to bool,
        sparse = true,
    )
    private val access: JsonShape = { it is JSONObject && !it.isNull("type") && (apiKey(it) || account(it)) }
    private val headers: JsonShape = { value ->
        value is JSONObject && value.keys().asSequence().all { value.opt(it) is String }
    }
    private val api = obj(
        "type" to oneOf("anthropic-messages", "openai-chat-completions", "openai-responses"),
        "baseUrl" to string,
        "headers" to headers,
        sparse = true,
    )
    private val providerConfig = obj(
        "group" to oneOf("standard-personal"),
        "logo" to obj("type" to oneOf("builtin"), "key" to id),
        "access" to access,
        "api" to api,
        "personalModelIds" to ::arrayOfIds,
        "modelOrder" to ::arrayOfIds,
        "visibility" to oneOf("visible", "hidden"),
        sparse = true,
    )
    private val nullableId: JsonShape = { it == null || it === JSONObject.NULL || id(it) }
    private val providerRule = obj(
        "providerId" to id,
        "templateId" to nullableId,
        "providerName" to nullableId,
        "enabled" to optional(bool),
        "config" to providerConfig,
    )
    private val selection = obj(
        "providerId" to nonBlank,
        "modelId" to nonBlank,
        "options" to optional(obj("reasoningLevel" to optional(nonBlank))),
    )

    private val levels: JsonShape = { values ->
        val seen = mutableSetOf<String>()
        values is JSONArray && values.length() > 0 && (0 until values.length()).all {
            val level = values.opt(it)
            level is String && level.isNotBlank() && seen.add(level)
        }
    }

    // 智能规则允许稀疏覆盖。手动规则必须提供可编辑字段；文件边界还允许两种旧版完整形状。
    private fun modelConfig(sparse: Boolean, manual: Boolean = false): JsonShape {
        val input = if (manual) {
            obj("supportsImage" to bool, "supportsVideo" to bool, "supportsPdf" to bool)
        } else {
            obj(
                "supportsText" to bool, "supportsImage" to bool, "supportsVideo" to bool,
                "supportsAudio" to bool, "supportsPdf" to bool, sparse = sparse,
            )
        }
        val properties = mutableMapOf(
            "contextWindow" to positiveInt,
            "inputFormat" to input,
            "supportsJsonSchemaOutput" to bool,
            "supportsNativeWebSearch" to bool,
            "supportsMidConversationSystem" to bool,
            "requiresMfjsToolSchema" to if (manual) optional(bool) else bool,
        )
        if (!manual) {
            properties["supportsToolCall"] = bool
            properties["outputFormat"] = obj("supportsText" to bool, sparse = sparse)
        }
        val limit = if (manual) {
            obj("max" to positiveInt)
        } else {
            obj("max" to positiveInt, "map" to optionMap("maxOutputTokens"), sparse = sparse)
        }
        val options = obj(
            "reasoningLevel" to obj("values" to levels, "map" to optionMap("reasoningLevel"), sparse = sparse),
            "maxOutputTokens" to limit,
            sparse = sparse,
        )
        return obj(
            "enabled" to optional { it === JSONObject.NULL || bool(it) },
            "properties" to obj(*properties.toList().toTypedArray(), sparse = sparse),
            "optionSpecs" to options,
            sparse = sparse,
        )
    }

    private val smartConfig = modelConfig(sparse = true)
    private val manualConfig = modelConfig(sparse = false, manual = true)
    private val legacyConfig = modelConfig(sparse = false)
    private val smartRule = obj("providerId" to id, "modelId" to id, "config" to smartConfig)
    private val editableConfig: JsonShape = { manualConfig(it) || legacyConfig(it) }
    private val manualRule = obj("providerId" to id, "modelId" to id, "config" to editableConfig)

    private fun JSONObject.rules(key: String, shape: JsonShape, visit: (JSONObject) -> Unit) {
        val rules = optJSONArray(key) ?: error("供应商配置缺少 $key 数组")
        for (i in 0 until rules.length()) {
            val rule = rules.optJSONObject(i)
            check(rule != null && shape(rule)) { "供应商配置 $key 规则格式错误" }
            visit(rule)
        }
    }

    fun validate(root: JSONObject) {
        check(root.length() == 2 && safeInteger(root.opt("schemaVersion")) == 1L) { "供应商版本格式错误" }
        val config = root.optJSONObject("config") ?: error("供应商配置缺少 config 对象")
        val fields = setOf("providerOrder", "providerConfigRules", "modelConfigRules", "defaultModelSelection")
        check(config.keys().asSequence().all { it in fields }) { "供应商配置字段错误" }
        check(!config.has("defaultModelSelection") || selection(config.opt("defaultModelSelection"))) { "默认模型格式错误" }
        check(!config.has("providerOrder") || arrayOfIds(config.opt("providerOrder"))) { "供应商排序格式错误" }
        val providers = config.optJSONObject("providerConfigRules")
        check(providers != null && providers.length() == 1) { "供应商规则格式错误" }
        val ids = mutableSetOf<String>()
        providers.rules("providerRules", providerRule) { rule ->
            val providerId = rule.getString("providerId")
            check(ids.add(providerId)) { "供应商 ID 重复" }
            check(!providerId.startsWith("account:") || !rule.getJSONObject("config").has("access")) { "账号供应商不允许设置凭据" }
        }
        val models = config.optJSONObject("modelConfigRules")
        check(models != null && models.length() == 2) { "模型规则格式错误" }
        val smart = mutableSetOf<Pair<String, String>>()
        models.rules("providerModelRules", smartRule) { smart.add(it.getString("providerId") to it.getString("modelId")) }
        models.rules("manualProviderModelRules", manualRule) {
            check((it.getString("providerId") to it.getString("modelId")) !in smart) { "同一模型不能同时声明智能和手动规则" }
        }
    }
}

/**
 * 内核直接解析恢复的原文。Android JSONTokener 会接受非标准语法、覆盖重复键并舍入数字，
 * 因而这里单独严格读取 provider_config.json；其 v1 数值字段全部是安全整数。
 */
private class ProviderJsonReader(
    private val source: String,
) {
    private var offset = 0

    fun read(): JSONObject {
        val root = value(0)
        require(root is JSONObject && peek() == null)
        return root
    }

    private fun peek(): Char? {
        while (offset < source.length && source[offset] in " \t\r\n") offset++
        return source.getOrNull(offset)
    }

    private fun take(c: Char): Boolean {
        if (peek() != c) return false
        offset++
        return true
    }

    private fun value(depth: Int): Any {
        require(depth <= MAX_DEPTH)
        if (take('{')) {
            val obj = JSONObject()
            if (take('}')) return obj
            do {
                val key = string()
                require(!obj.has(key) && take(':'))
                obj.put(key, value(depth + 1))
            } while (take(','))
            require(take('}'))
            return obj
        }
        if (take('[')) {
            val array = JSONArray()
            if (take(']')) return array
            do {
                array.put(value(depth + 1))
            } while (take(','))
            require(take(']'))
            return array
        }
        if (peek() == '"') return string()
        val token = requireNotNull(LITERAL.matchAt(source, offset)).value
        offset += token.length
        return when (token) {
            "true" -> true
            "false" -> false
            "null" -> JSONObject.NULL
            else -> requireNotNull(parseInteger(token))
        }
    }

    private fun string(): String {
        require(take('"'))
        val result = StringBuilder()
        while (offset < source.length) {
            val c = source[offset++]
            require(c >= ' ')
            when (c) {
                '"' -> return result.toString()
                '\\' -> result.append(escape())
                else -> result.append(c)
            }
        }
        throw IllegalArgumentException()
    }

    private fun escape(): Char {
        val c = requireNotNull(source.getOrNull(offset++))
        if (c == 'u') {
            val hex = requireNotNull(HEX.matchAt(source, offset)).value
            offset += hex.length
            return hex.toInt(16).toChar()
        }
        return when (c) {
            '"', '\\', '/' -> c
            'b' -> '\b'
            'f' -> '\u000c'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            else -> throw IllegalArgumentException()
        }
    }

    private companion object {
        const val MAX_DEPTH = 32
        val LITERAL = Regex("true|false|null|-?$NUMBER")
    }
}

/**
 * 对齐 @zcode/model-option-map 的 compileModelOptionMap：只解析 restricted CEL，不执行备份中的表达式。
 * 每层表达式返回的是「结果一定是对象」，不是语法是否合法；语法错误用 require 中止，不回显配置内容。
 * 只接受真正的标点作为分隔符；另限制嵌套深度，避免不受信任的备份耗尽预检线程栈。
 */
private class OptionMapParser(private val source: String, private val variable: String) {
    private val lexer = TOKEN.matcher(source)
    private var offset = 0
    private var token: String? = null
    private var quoted = false

    fun isValid(): Boolean = try {
        next()
        expression(0) && token == null
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun expression(depth: Int): Boolean {
        var objectResult = operand(depth)
        // 二元运算均不返回对象；无需建 AST 或区分它们之间的优先级，只需验证操作数齐全。
        while (!quoted && token in BINARY) {
            next()
            operand(depth)
            objectResult = false
        }
        if (!take("?")) return objectResult
        val whenTrue = expression(depth + 1)
        require(take(":"))
        val whenFalse = expression(depth + 1)
        return whenTrue && whenFalse
    }

    private fun operand(depth: Int): Boolean {
        require(depth <= MAX_DEPTH)
        val current = requireNotNull(token)
        val literal = quoted
        next()
        if (literal) return false
        when (current) {
            "!", "+", "-" -> operand(depth + 1)
            "(" -> {
                val result = expression(depth + 1)
                require(take(")"))
                return result
            }
            "{" -> {
                entries("}", depth)
                return true
            }
            "[" -> entries("]", depth)
            variable, "true", "false", "null" -> Unit

            else -> {
                // CEL 表达式可以使用小数，不能套用配置字段的正整数限制。
                require(current[0] in '0'..'9' && boundedNumber(current) != null)
            }
        }
        return false
    }

    private fun entries(end: String, depth: Int) {
        // 内核按 token.value 判断空容器，首个键/元素即使加引号也不能恰好是结束符。
        require(!quoted || token != end)
        if (take(end)) return
        val keys = if (end == "}") mutableSetOf<String>() else null
        do {
            if (keys != null) {
                require(quoted && keys.add(requireNotNull(token)))
                next()
                require(take(":"))
            }
            expression(depth + 1)
        } while (take(","))
        require(take(end))
    }

    private fun take(text: String): Boolean {
        if (quoted || token != text) return false
        next()
        return true
    }

    private fun next() {
        while (offset < source.length) {
            val c = source[offset]
            if (c !in '\t'..'\r' && !Character.isSpaceChar(c) && c != '\uFEFF') break
            offset++
        }
        val c = source.getOrNull(offset)
        quoted = c == '\'' || c == '"'
        token = when {
            c == null -> null
            quoted -> string(c)
            else -> {
                require(lexer.region(offset, source.length).lookingAt())
                offset = lexer.end()
                lexer.group()
            }
        }
    }

    private fun string(quote: Char): String {
        offset++
        val value = StringBuilder()
        while (offset < source.length) {
            when (val c = source[offset++]) {
                quote -> return value.toString()
                '\n', '\r' -> throw IllegalArgumentException()
                '\\' -> value.append(escape())
                else -> value.append(c)
            }
        }
        throw IllegalArgumentException()
    }

    private fun escape(): Char = when (val c = requireNotNull(source.getOrNull(offset++))) {
        '\'', '"', '\\' -> c
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            val hex = requireNotNull(HEX.matchAt(source, offset)).value
            offset += hex.length
            hex.toInt(16).toChar()
        }
        else -> throw IllegalArgumentException()
    }

    private companion object {
        const val MAX_DEPTH = 64
        val BINARY = setOf("&&", "||", "==", "!=", "<=", ">=", "<", ">", "+", "-", "*", "/", "%")
        val TOKEN: Pattern = Pattern.compile(
            """[a-zA-Z_][a-zA-Z_0-9]*|$NUMBER|&&|\|\||==|!=|<=|>=|.""",
        )
    }
}
