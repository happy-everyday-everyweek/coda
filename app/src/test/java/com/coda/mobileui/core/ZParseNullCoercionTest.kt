package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #947：Android 的 JSONObject.optString 会把显式 JSON null 读成字面量 "null"
 * （非空，能通过 isEmpty()/isNotEmpty() 过滤）。这些用例钉住 ZCodeModels 各
 * 解析入口的 isNull 守卫，防止 null 再次混进模型键、命令名、待办与消息渲染。
 */
class ZParseNullCoercionTest {
    @Test
    fun modelOptionsSkipNullRefsAndFallBackLabels() {
        val root =
            AndroidJsonObject(
                """{"settings":{"model":{"available":[
                    {"ref":{"providerId":null,"modelId":"m"}},
                    {"ref":{"providerId":"p","modelId":null}},
                    {"ref":{"providerId":"p","modelId":"m"},"label":null,"providerLabel":null,
                     "reasoning":{"levels":[{"value":null,"label":"x"},{"value":"low","label":null}],
                                  "defaultLevel":null}}
                ]}}}""",
            )
        val options = ZParse.parseModelOptions(root)
        assertEquals(1, options.size)
        assertEquals("p/m", options[0].key)
        assertEquals("label 缺失/null 时回退到 modelId", "m", options[0].label)
        assertNull(options[0].providerLabel)
        assertEquals(listOf(ZModelLevel("low", "low")), options[0].levels)
        assertNull(options[0].defaultLevel)
    }

    @Test
    fun thoughtLevelsSkipNullKeys() {
        val levels =
            AndroidJsonObject(
                """{"settings":{"thoughtLevel":{"available":[
                    {"value":null,"label":"a"},{"value":"high","label":null}
                ]}}}""",
            )
        assertEquals(listOf(ZModelLevel("high", "high")), ZParse.parseThoughtLevels(levels))

        val withNullCurrent =
            AndroidJsonObject("""{"settings":{"thoughtLevel":{"current":null,"defaultLevel":"high"}}}""")
        assertEquals("high", ZParse.parseCurrentThoughtLevel(withNullCurrent))
        assertNull(
            ZParse.parseCurrentThoughtLevel(
                AndroidJsonObject("""{"settings":{"thoughtLevel":{"current":null,"defaultLevel":null}}}"""),
            ),
        )
    }

    @Test
    fun currentSelectionRejectsNullModelKeysAndLevel() {
        assertNull(
            ZParse.parseCurrentSelection(
                AndroidJsonObject("""{"settings":{"model":{"current":{"providerId":null,"modelId":"m"}}}}"""),
            ),
        )
        assertNull(
            ZParse.parseCurrentSelection(
                AndroidJsonObject("""{"settings":{"model":{"current":{"providerId":"p","modelId":null}}}}"""),
            ),
        )
        val selection =
            ZParse.parseCurrentSelection(
                AndroidJsonObject(
                    """{"settings":{"model":{"current":{"providerId":"p","modelId":"m",
                       "options":{"reasoningLevel":null}}}}}""",
                ),
            )
        assertNotNull(selection)
        assertEquals("p", selection!!.first)
        assertEquals("m", selection.second)
        assertNull("显式 null 的 reasoningLevel 不能落字面量 \"null\"", selection.third)
    }

    @Test
    fun slashCommandsWithNullNameAreSkipped() {
        val root =
            AndroidJsonObject(
                """{"slashCommands":[
                    {"name":null,"description":"gone"},
                    {"name":"compact","description":null,"inputHint":null}
                ]}""",
            )
        val commands = ZParse.parseSlashCommands(root)
        assertEquals(1, commands.size)
        assertEquals("compact", commands[0].name)
        assertEquals("", commands[0].description)
        assertNull("显式 null 的 inputHint 不能渲染成 \"null\"", commands[0].inputHint)
    }

    @Test
    fun todosWithNullContentAreSkippedAndDefaultsKept() {
        val root =
            AndroidJsonObject(
                """{"todos":[
                    {"content":null,"status":"completed"},
                    {"content":"写测试","status":null,"priority":null}
                ]}""",
            )
        val todos = ZParse.parseTodos(root)
        assertEquals(1, todos.size)
        assertEquals("写测试", todos[0].content)
        assertEquals("pending", todos[0].status)
        assertEquals("medium", todos[0].priority)
    }

    @Test
    fun messageFieldsNeverBecomeTheStringNull() {
        val root =
            AndroidJsonObject(
                """{"messages":[{"info":{"id":"m1","role":null},"parts":[
                    {"type":"text","text":null},
                    {"type":"reasoning","text":null},
                    {"type":"tool","tool":null,"state":{"status":null}},
                    {"type":"file","filename":null,"mime":"image/png","url":null},
                    {"type":"file","filename":"ok.png","mime":"image/png","url":"zcode-artifact://ok"}
                ]}]}""",
            )
        val message = ZParse.parseMessages(root).single()
        assertEquals("role 显式 null 不能落字面量 \"null\"", "", message.role)
        assertEquals("", message.text())

        val reasoning = message.parts.filterIsInstance<ZPart.Reasoning>().single()
        assertEquals("", reasoning.text)

        val tool = message.parts.filterIsInstance<ZPart.ToolPart>().single()
        assertEquals("", tool.tool)
        assertEquals("scheduled", tool.status)

        val files = message.parts.filterIsInstance<ZPart.FilePart>()
        assertEquals("url 为 null 的附件与空 url 一样跳过", 1, files.size)
        assertEquals("ok.png", files[0].filename)
    }

    @Test
    fun filePartWithNullFilenameFallsBackToAttachmentLabel() {
        val root =
            AndroidJsonObject(
                """{"messages":[{"info":{"id":"m1","role":"user"},"parts":[
                    {"type":"file","filename":null,"mime":"image/png","url":"zcode-artifact://a"}
                ]}]}""",
            )
        val file =
            ZParse
                .parseMessages(root)
                .single()
                .parts
                .filterIsInstance<ZPart.FilePart>()
                .single()
        assertEquals("附件", file.filename)
    }

    @Test
    fun sessionInfoKeepsNullTitleSourceAsNull() {
        val root =
            AndroidJsonObject(
                """{"sessions":[
                    {"sessionId":"s1","title":null,"status":null,"mode":null,"titleSource":null},
                    {"sessionId":"s2","titleSource":"auto"}
                ]}""",
            )
        val sessions = ZParse.parseSessionInfos(root)
        assertEquals(2, sessions.size)
        assertEquals("", sessions[0].title)
        assertEquals("idle", sessions[0].status)
        assertEquals("build", sessions[0].mode)
        assertNull("titleSource 显式 null 不能落字面量 \"null\"", sessions[0].titleSource)
        assertEquals("auto", sessions[1].titleSource)
    }
}

/**
 * 复刻 Android org.json 的 optString 语义：显式 JSON null 返回字面量 "null"，
 * 缺失键才返回默认值。JVM 单测依赖的 org.json:json 会把 null 当缺失处理，
 * 直接用它断言时，守卫被删掉测试也照样通过；这里把嵌套对象/数组一并包装，
 * 让解析入口内部取到的都是 Android 的语义。
 */
private class AndroidJsonObject(
    source: String,
) : JSONObject(source) {
    override fun optString(name: String): String = if (isNull(name)) "null" else super.optString(name)

    override fun optString(
        name: String,
        fallback: String,
    ): String = if (isNull(name)) "null" else super.optString(name, fallback)

    override fun optJSONObject(name: String): JSONObject? = super.optJSONObject(name)?.let { AndroidJsonObject(it.toString()) }

    override fun optJSONArray(name: String): JSONArray? = super.optJSONArray(name)?.let { AndroidJsonArray(it) }
}

private class AndroidJsonArray(
    source: JSONArray,
) : JSONArray(source.toString()) {
    override fun optJSONObject(index: Int): JSONObject? = super.optJSONObject(index)?.let { AndroidJsonObject(it.toString()) }

    override fun optJSONArray(index: Int): JSONArray? = super.optJSONArray(index)?.let { AndroidJsonArray(it) }
}
