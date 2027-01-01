package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.math.BigDecimal

class ProviderRestoreSchemaTest {
    private val payload = JSONObject(
        """{"schemaVersion":1,"config":{
            "providerOrder":["p"],"providerConfigRules":{"providerRules":[]},
            "modelConfigRules":{"manualProviderModelRules":[],"providerModelRules":[
                {"providerId":"p","modelId":"m","config":{}}
            ]}
        }}""",
    )
    private val config = payload.getJSONObject("config")

    private fun validateMap(option: String, source: Any) {
        val specs = JSONObject().put(option, JSONObject().put("map", source))
        config.getJSONObject("modelConfigRules").getJSONArray("providerModelRules").getJSONObject(0)
            .getJSONObject("config").put("optionSpecs", specs)
        ProviderRestoreSchema.validate(payload)
    }

    @Test
    fun `token limits and context windows must be exact positive safe integers`() {
        val model =
            config
                .getJSONObject("modelConfigRules")
                .getJSONArray("providerModelRules")
                .getJSONObject(0)
                .getJSONObject("config")
        val properties = JSONObject()
        val limit = JSONObject()
        model.put("properties", properties).put("optionSpecs", JSONObject().put("maxOutputTokens", limit))
        for ((target, name) in listOf(properties to "contextWindow", limit to "max")) {
            for (bad in listOf(0, -1, 1.5, 9_007_199_254_740_993L, BigDecimal("1.00000000000000001"))) {
                target.put(name, bad)
                assertThrows("$name: $bad", IllegalStateException::class.java) { ProviderRestoreSchema.validate(payload) }
            }
            target.put(name, 9_007_199_254_740_991L)
            ProviderRestoreSchema.validate(payload)
        }
    }

    @Test
    fun `providerOrder may be omitted but must be an array of nonempty strings when present`() {
        config.remove("providerOrder")
        ProviderRestoreSchema.validate(payload)
        config.put("providerOrder", JSONArray())
        ProviderRestoreSchema.validate(payload)
        for (bad in listOf(JSONObject.NULL, "p", JSONObject(), JSONArray().put(1), JSONArray().put(""))) {
            config.put("providerOrder", bad)
            assertThrows(IllegalStateException::class.java) { ProviderRestoreSchema.validate(payload) }
        }
    }

    @Test
    fun `every bundled kernel option map passes preflight for its own option`() {
        val asset = File("src/main/assets/core/provider/zcode-builtin.json")
        val rules = JSONObject(asset.readText()).getJSONObject("config").getJSONObject("modelConfigRules")
        val tested = mutableSetOf<String>()
        for (key in rules.keys()) {
            val group = rules.getJSONArray(key)
            for (i in 0 until group.length()) {
                val specs = group.getJSONObject(i).getJSONObject("config").optJSONObject("optionSpecs") ?: continue
                for (name in specs.keys()) {
                    val map = specs.optJSONObject(name)?.opt("map") ?: continue
                    validateMap(name, map)
                    tested.add(name)
                }
            }
        }
        assertEquals(setOf("reasoningLevel", "maxOutputTokens"), tested)
    }

    @Test
    fun `restricted CEL permits nested expressions numbers escapes and both quote styles`() {
        validateMap("reasoningLevel", """{'x': [null, true, false, '\u007d', "\"", 'it\'s', ']', reasoningLevel]}""")
        validateMap("maxOutputTokens", """!(maxOutputTokens <= 0) ? ({'n': +maxOutputTokens * 1.5e-1 - 2}) : {}""")
    }

    @Test
    fun `invalid syntax identifiers and non-object results are rejected for both options`() {
        val invalid = listOf(
            1, " ", "{", "{} trailing", "{'x': [1, 2}", "{'x': (true]}", "{x: true}", "{'x':}", "{'x':1,}",
            """{'x':true,"\u0078":false}""", """{'x':'\q'}""", "{'x':'unterminated}", "{'x':01}", "{'x':1e309}",
            "{'}': 1}", "{'x':[']']}", "{'x' ':' true}", "{'x':true false}",
            "{'x':9007199254740992}", "{'x':true &&}", "true ? {}", "true ? {} : []", "{} + {}", "!{}", "[]",
            "(".repeat(1000) + "{}" + ")".repeat(1000),
        )
        for (option in listOf("reasoningLevel", "maxOutputTokens")) {
            val other = if (option == "reasoningLevel") "maxOutputTokens" else "reasoningLevel"
            for (bad in invalid + listOf("{'x': $other}", "{'x': $option()}", "{'x': $option.value}")) {
                assertThrows("$option: $bad", IllegalStateException::class.java) { validateMap(option, bad) }
            }
        }
    }
}
