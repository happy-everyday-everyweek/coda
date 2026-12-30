package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject

private typealias JsonShape = (Any?) -> Boolean

/**
 * 备份边界对应内核 provider-config-file-codec 和 rule-data-schema 的个人配置（v1）。
 * 整份规则按 strict 对象解析；多余的键也会让内核丢弃整个 overlay。不能走 load 的兼容迁移，
 * 也不能用 optString / optBoolean 把错误类型转成合法值。错误消息不带字段值（可能含密钥）。
 */
internal object ProviderRestoreSchema {
    private val string: JsonShape = { it is String }
    private val id: JsonShape = { it is String && it.isNotEmpty() }
    private val nonBlank: JsonShape = { it is String && it.isNotBlank() }
    private val bool: JsonShape = { it is Boolean }
    private val positiveInt: JsonShape = { it is Number && it.toDouble() > 0 && it.toDouble() % 1 == 0.0 }

    private fun optional(shape: JsonShape): JsonShape = { it == null || shape(it) }

    private fun oneOf(vararg choices: String): JsonShape = { it is String && it in choices }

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
        val limit = if (manual) obj("max" to positiveInt) else obj("max" to positiveInt, "map" to id, sparse = sparse)
        val options = obj(
            "reasoningLevel" to obj("values" to levels, "map" to id, sparse = sparse),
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
        check(root.length() == 2 && root.opt("schemaVersion") == 1) { "供应商版本格式错误" }
        val config = root.optJSONObject("config") ?: error("供应商配置缺少 config 对象")
        val fields = setOf("providerOrder", "providerConfigRules", "modelConfigRules", "defaultModelSelection")
        check(config.keys().asSequence().all { it in fields }) { "供应商配置字段错误" }
        check(!config.has("defaultModelSelection") || selection(config.opt("defaultModelSelection"))) { "默认模型格式错误" }
        check(arrayOfIds(config.opt("providerOrder"))) { "供应商排序格式错误" }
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
