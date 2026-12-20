package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/**
 * OCR #948：快照模型必须不可变。
 *
 * `ZSessionInfo` / `ZModelOption` / 各 `ZPart` 子类的字段改为只读 `val` 之后，
 * 更新只能走 `copy()`，列表 diff / 去重也改为按结构相等而不是引用身份。
 * 这些用例钉住 copy 的独立性、结构相等与解析结果的稳定性；如果以后有人把字段
 * 改回 `var`，编译期就会挡住原地赋值，这里则挡住相等语义退化。
 */
class ZCodeModelsImmutabilityTest {
    @Test
    fun sessionCopyUpdatesOnlyTheCopy() {
        val original =
            ZSessionInfo(
                id = "s1",
                title = "旧标题",
                status = "idle",
                mode = "build",
                updatedAt = 1L,
                workspacePath = "/w",
                titleSource = "auto",
            )
        val updated = original.copy(title = "新标题", status = "running", updatedAt = 2L)

        assertNotSame("copy 必须产生新实例", original, updated)
        assertEquals("旧实例不能被连带改掉", "旧标题", original.title)
        assertEquals("idle", original.status)
        assertEquals(1L, original.updatedAt)
        assertEquals("新标题", updated.title)
        assertEquals("running", updated.status)
        assertEquals("未改动的字段要原样带过去", "/w", updated.workspacePath)
        assertEquals("auto", updated.titleSource)
    }

    @Test
    fun sessionEqualityIsStructural() {
        val a = ZSessionInfo("s1", "t", "idle", "build", 1L, null, null)
        val b = ZSessionInfo("s1", "t", "idle", "build", 1L, null, null)
        val c = a.copy(title = "other")

        assertEquals("同值会话摘要必须相等（不能退回引用比较）", a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun modelOptionCopyKeepsOriginal() {
        val original =
            ZModelOption(
                providerId = "p",
                modelId = "m",
                label = "模型",
                providerLabel = "供应商",
                contextWindow = 100,
                levels = listOf(ZModelLevel("low", "低")),
                defaultLevel = "low",
            )
        val updated = original.copy(contextWindow = 200, levels = listOf(ZModelLevel("high", "高")))

        assertEquals(100, original.contextWindow)
        assertEquals(listOf(ZModelLevel("low", "低")), original.levels)
        assertEquals(200, updated.contextWindow)
        assertEquals(listOf(ZModelLevel("high", "高")), updated.levels)
        assertEquals("p/m", updated.key)
    }

    @Test
    fun partsUseStructuralEquality() {
        assertEquals(ZPart.Text("hello"), ZPart.Text("hello"))
        assertEquals(ZPart.Text("hello").hashCode(), ZPart.Text("hello").hashCode())
        assertNotEquals(ZPart.Text("hello"), ZPart.Text("world"))

        assertEquals(ZPart.Reasoning("think"), ZPart.Reasoning("think"))
        assertNotEquals(ZPart.Reasoning("think"), ZPart.Reasoning("other"))

        val tool =
            ZPart.ToolPart(
                callId = "c1",
                tool = "read",
                status = "completed",
                input = "{}",
                output = "ok",
                title = "读取",
                durationMs = 5L,
                parentToolUseId = null,
            )
        assertEquals(tool, tool.copy())
        assertNotEquals(tool, tool.copy(status = "running"))
        assertEquals(tool.hashCode(), tool.copy().hashCode())

        val file = ZPart.FilePart("a.png", "image/png", "zcode-artifact://a", 1L, 2, 3, true)
        assertEquals(file, file.copy())
        assertNotEquals(file, file.copy(previewReady = false))
    }

    @Test
    fun parsedPartsCanBeComparedAcrossParses() {
        val raw =
            JSONObject(
                """{"messages":[{"info":{"id":"m1","role":"assistant"},"parts":[
                    {"type":"text","text":"hi"},
                    {"type":"tool","callID":"c1","tool":"read","state":{"status":"completed","output":"ok"}},
                    {"type":"file","filename":"a.png","mime":"image/png","url":"zcode-artifact://a"}]}]}""",
            )
        val first = ZParse.parseMessages(raw)[0].parts
        val second = ZParse.parseMessages(raw)[0].parts

        // 之前这些子类是普通 class，equals 是引用比较，两次解析永远不相等。
        assertEquals("两次解析同一快照必须得到结构相等的部件列表", first, second)
    }
}
