package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S2-0104：Kotlin 侧与 Node/Rust 执行同一份 canonical PA golden fixtures。
 *
 * fixture 由 `platform/tools/pa-golden.mjs` 生成，`platform/test/pa/golden.test.mjs`
 * 与 `platform/core-rs/crates/pa-contract/tests/golden.rs` 已分别校验；这里校验第三端，
 * 三端输出必须完全一致。
 */
class PaGoldenTest {
    private fun fixture(): JSONObject {
        val candidates =
            listOf(
                File("../platform/fixtures/pa-golden/golden.json"),
                File("platform/fixtures/pa-golden/golden.json"),
                File(System.getProperty("user.dir"), "../platform/fixtures/pa-golden/golden.json"),
            )
        val file =
            candidates.firstOrNull { it.exists() }
                ?: throw AssertionError("找不到 golden fixture，尝试过：${candidates.joinToString { it.path }}")
        return JSONObject(file.readText())
    }

    private fun message(
        json: JSONObject,
        profileId: String,
    ): PaMessage {
        val attachments = json.optJSONArray("attachments") ?: JSONArray()
        val list =
            (0 until attachments.length()).map { index ->
                val item = attachments.getJSONObject(index)
                PaMessage.Attachment(
                    artifactId = item.getString("artifactId"),
                    name = item.getString("name"),
                    mimeType = item.getString("mimeType"),
                    size = item.getLong("size"),
                )
            }
        return PaMessage(
            id = json.getString("id"),
            paId = profileId,
            sourceNode = json.getString("sourceNode"),
            role = json.getString("role"),
            content = json.getString("content"),
            attachments = list,
            replyTo = if (json.isNull("replyTo")) null else json.getString("replyTo"),
            seq = json.getInt("seq"),
            hlc = json.getString("hlc"),
        )
    }

    private fun messages(
        array: JSONArray,
        profileId: String,
    ): List<PaMessage> = (0 until array.length()).map { message(array.getJSONObject(it), profileId) }

    @Test
    fun goldenScenariosMatchNodeAndRust() {
        val fixture = fixture()
        val profileId = fixture.getString("profileId")
        val scenarios = fixture.getJSONArray("scenarios")
        assertTrue("fixture 至少要有场景", scenarios.length() > 0)

        for (index in 0 until scenarios.length()) {
            val scenario = scenarios.getJSONObject(index)
            val local = messages(scenario.getJSONArray("local"), profileId)
            val incoming = messages(scenario.getJSONArray("incoming"), profileId)
            assertScenario(scenario, PaMerge.merge(local, incoming))
        }
    }

    /** 逐字段对比一个场景：把断言拆开，避免单个方法过长。 */
    private fun assertScenario(
        scenario: JSONObject,
        result: PaMerge.Result,
    ) {
        val name = scenario.getString("name")
        val expect = scenario.getJSONObject("expect")

        assertEquals(
            "$name: 全序",
            expect.getJSONArray("order").toString(),
            JSONArray(result.view.map { it.message.id }).toString(),
        )
        assertEquals("$name: added", expect.getInt("added"), result.added)
        assertEquals("$name: duplicates", expect.getInt("duplicates"), result.duplicates)
        assertEquals("$name: nextCursor", nextCursor(expect), result.nextCursor)
        assertView(name, expect.getJSONArray("view"), result)
        assertEquals("$name: orphans", expect.getJSONArray("orphans").toString(), JSONArray(result.orphans).toString())
        assertConflicts(name, expect, result)
        assertEquals(
            "$name: rejectedIds",
            expect.getJSONArray("rejectedIds").toString(),
            JSONArray(result.rejectedIds).toString(),
        )
    }

    private fun nextCursor(expect: JSONObject): String? = if (expect.isNull("nextCursor")) null else expect.getString("nextCursor")

    private fun assertView(
        name: String,
        expectedView: JSONArray,
        result: PaMerge.Result,
    ) {
        assertEquals("$name: view 数量", expectedView.length(), result.view.size)
        for (i in 0 until expectedView.length()) {
            val expected = expectedView.getJSONObject(i)
            val actual = result.view[i]
            assertEquals("$name: view[$i].id", expected.getString("id"), actual.message.id)
            assertEquals("$name: view[$i].replyTo", optionalString(expected, "replyTo"), actual.message.replyTo)
            assertEquals(
                "$name: view[$i].replyToResolved",
                if (expected.isNull("replyToResolved")) null else expected.getBoolean("replyToResolved"),
                actual.replyToResolved,
            )
            assertEquals("$name: view[$i].replyToMissing", expected.getBoolean("replyToMissing"), actual.replyToMissing)
        }
    }

    private fun optionalString(
        json: JSONObject,
        key: String,
    ): String? = if (json.isNull(key)) null else json.getString(key)

    private fun assertConflicts(
        name: String,
        expect: JSONObject,
        result: PaMerge.Result,
    ) {
        assertEquals(
            "$name: idConflicts",
            expect.getJSONArray("idConflicts").toString(),
            JSONArray(result.idConflicts.map { JSONObject().put("id", it.id).put("kept", it.kept) }).toString(),
        )
        assertEquals(
            "$name: seqConflicts",
            expect.getJSONArray("seqConflicts").toString(),
            JSONArray(result.seqConflicts.map { seqConflictJson(it) }).toString(),
        )
    }

    private fun seqConflictJson(conflict: PaMerge.SeqConflict): JSONObject =
        JSONObject()
            .put("sourceNode", conflict.sourceNode)
            .put("seq", conflict.seq)
            .put("ids", JSONArray(conflict.ids))
            .put("kept", JSONArray(conflict.ids))

    @Test
    fun mergeIsOrderIndependent() {
        val fixture = fixture()
        val profileId = fixture.getString("profileId")
        val scenarios = fixture.getJSONArray("scenarios")
        for (index in 0 until scenarios.length()) {
            val scenario = scenarios.getJSONObject(index)
            val local = messages(scenario.getJSONArray("local"), profileId)
            val incoming = messages(scenario.getJSONArray("incoming"), profileId)
            val forward = PaMerge.merge(local, incoming).view.map { it.message.id }
            val reverse = PaMerge.merge(incoming, local).view.map { it.message.id }
            assertEquals("${scenario.getString("name")}: 依赖输入顺序", forward, reverse)
        }
    }

    @Test
    fun hlcPrimitivesMatchContract() {
        assertEquals("001700000000000:000000:dev_a", PaCanonical.formatHlc(1_700_000_000_000L, 0, "dev_a"))
        assertEquals(1_700_000_000_000L, PaCanonical.parseHlc("001700000000000:000000:dev_a").physical)
        assertTrue(PaCanonical.compareHlc("001700000000000:000000:dev_a", "001700000000000:000001:dev_a") < 0)
        assertTrue(PaCanonical.compareHlc("001700000000000:000000:dev_a", "001700000000000:000000:dev_b") < 0)
        assertTrue(runCatching { PaCanonical.parseHlc("bogus") }.isFailure)
    }

    @Test
    fun legacyCoreShapeMapsToCanonical() {
        val mapped =
            PaCompat.toCanonical(
                mapOf(
                    "id" to "pm_00000000000000000000000000000001",
                    "profileId" to "pa_00000000000000000000000000000001",
                    "sourceNodeId" to "dev_a",
                    "text" to "hello",
                    "createdAt" to "2023-11-14T22:13:20.000Z",
                    "seq" to 1,
                ),
            )
        assertEquals("core", mapped.legacy)
        assertEquals("hello", mapped.message.content)
        assertEquals("dev_a", mapped.message.sourceNode)
        assertEquals("001700000000000:000000:dev_a", mapped.message.hlc)
        assertTrue(PaCanonical.validate(mapped.message).isEmpty())
    }
}
