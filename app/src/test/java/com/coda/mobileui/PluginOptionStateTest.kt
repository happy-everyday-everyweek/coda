package com.coda.mobileui

import com.coda.mobileui.core.CodaExtras
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginOptionStateTest {
    private fun newState(
        type: String = "number",
        current: Any? = null,
        default: Any? = null,
    ) = PluginOptionState(
        CodaExtras.PluginConfigOption(
            key = "value",
            title = null,
            description = null,
            type = type,
            default = default,
            required = false,
            sensitive = false,
            current = current,
        ),
    )

    private fun assertRejected(state: PluginOptionState) {
        val options = JSONObject()
        val clear = mutableListOf<String>()
        assertFalse(state.text, state.writeTo(options, clear))
        assertTrue(state.numberError)
        assertFalse(options.has("value"))
        assertTrue(clear.isEmpty())
    }

    private fun savedValue(state: PluginOptionState): Any {
        val options = JSONObject()
        assertTrue(state.text, state.writeTo(options, mutableListOf()))
        return options.get("value")
    }

    @Test
    fun invalidPasteAndUneditedInvalidDefaultsCannotReachJson() {
        val invalid =
            listOf(
                "NaN", "Infinity", "+Infinity", "-Infinity", "1e309", "-1e309", "9".repeat(309),
                "1e-999", "1.2.3", "--1", "abc", "1f", "0x1p0",
            )
        for (value in invalid) {
            val state = newState(current = 7)
            state.edit(value)
            assertEquals(value, "7", state.text)
            assertRejected(state)
            state.edit("0.5")
            assertEquals(0.5, savedValue(state))
            // 已有配置和默认值不经过输入过滤，保存时也必须拒绝，不能回退成字符串。
            assertRejected(newState(default = value))
        }
        assertRejected(newState(current = Double.NaN))
        assertRejected(newState(current = Double.POSITIVE_INFINITY))
    }

    @Test
    fun incompleteEditsAreAllowedButNotSaved() {
        val state = newState()
        for (value in listOf("-", "+", ".", "-.", "+.", "1e", "1E-", "1e+")) {
            state.edit(value)
            assertEquals(value, state.text)
            assertFalse(state.numberError)
            assertRejected(state)
        }
        state.edit("1e+3")
        assertEquals(1000.0, savedValue(state))
    }

    @Test
    fun signedIntegersAndDecimalsKeepTheirNumericTypes() {
        val state = newState()
        val valid =
            mapOf(
                "-42" to -42L,
                " +7 " to 7L,
                Long.MAX_VALUE.toString() to Long.MAX_VALUE,
                Long.MIN_VALUE.toString() to Long.MIN_VALUE,
                "0.1" to 0.1,
                "-.5" to -0.5,
                "+1.005" to 1.005,
                "-1.25e-2" to -0.0125,
                "0.0" to 0.0,
                // 最大有限数的展示文本也有 309 位，不能只凭长度拦截。
                CodaExtras.doubleText(Double.MAX_VALUE) to Double.MAX_VALUE,
            )
        for ((value, expected) in valid) {
            state.edit(value)
            assertEquals(value, expected, savedValue(state))
        }
    }

    @Test
    fun emptyClearsOnlyExistingValuesAndNonNumbersAreUnchanged() {
        val options = JSONObject()
        val clear = mutableListOf<String>()
        assertTrue(newState().writeTo(options, clear))
        assertTrue(clear.isEmpty())
        val number = newState(current = -2.0)
        number.edit("  ")
        assertTrue(number.writeTo(options, clear))
        assertEquals(listOf("value"), clear)
        assertFalse(options.has("value"))
        assertEquals("NaN", savedValue(newState(type = "string").apply { edit(" NaN ") }))
        assertEquals(false, savedValue(newState(type = "boolean", default = true).apply { checked = false }))
    }
}
