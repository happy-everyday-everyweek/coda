package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 通用聊天记录导入（#1107）。
 *
 * 这一层之前完全没有生产调用点：注册表能识别五个来源，但只有 DeepSeek
 * 与 Coda 备份真正接进了导入路径。这里把「识别 → 解析 → 统一 IR → 建会话」
 * 逐来源钉住，重点在两件容易出错的事：
 *
 * 1. 裸 `.jsonl` / `.json` 不是 zip，不能被当成损坏的压缩包拒掉；
 * 2. 识别出来的来源必须真的能产出会话，而不是只在能力矩阵里出现。
 */
class ChatImportSourcesTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir =
            kotlin.io.path
                .createTempDirectory("chat-import")
                .toFile()
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    // ------------------------------------------------------------ ChatGPT

    @Test
    fun `识别 zip 里的 conversations_json 并数出会话数`() {
        val zip = zipOf("conversations.json" to conversationsJson(3).toString())
        val detected = ChatImportSources.detect(zip)
        assertNotNull(detected)
        assertEquals("chatgpt", detected!!.adapter.id)
        assertEquals(3, detected.count)
        assertEquals(3, detected.total)
    }

    @Test
    fun `ChatGPT 导出逐会话建会话并保留正文`() {
        val zip = zipOf("conversations.json" to conversationsJson(2).toString())
        val created = mutableListOf<JSONObject>()
        val report =
            ChatImportSources.import(zip, "chatgpt") { history ->
                created.add(history)
                true
            }
        assertEquals(2, report.imported)
        assertEquals(0, report.skipped)
        assertEquals(listOf("会话 1", "会话 2"), created.map { it.optString("title") })
        // 正文要真的落到 messages 里：只数条数会让「导入了空会话」也算通过。
        val messages = created[0].getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("问 1", messages.getJSONObject(0).getString("content"))
        assertEquals("答 1", messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun `会话数超过上限时截断并如实报告总数`() {
        val zip = zipOf("conversations.json" to conversationsJson(5).toString())
        val detected = ChatImportSources.detect(zip, limit = 2)
        assertNotNull(detected)
        assertEquals(2, detected!!.count)
        assertEquals(5, detected.total)
    }

    // ------------------------------------------------------------ 裸文件

    @Test
    fun `裸 Codex 转录按单文件识别并导入`() {
        val file = write("rollout-2024.jsonl", codexJsonl())
        val detected = ChatImportSources.detect(file)
        assertNotNull(detected)
        assertEquals("codex", detected!!.adapter.id)
        assertEquals(1, detected.count)

        val created = mutableListOf<JSONObject>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(file, "codex", onProgress = { done, total -> progress.add(done to total) }) { history ->
                created.add(history)
                true
            }
        assertEquals(listOf(0 to 1, 1 to 1), progress)
        assertEquals(1, report.imported)
        assertEquals("Codex 会话", created[0].optString("title"))
        assertEquals(2, created[0].getJSONArray("messages").length())
    }

    @Test
    fun `裸 Claude Code 转录按单文件识别并导入`() {
        val file = write("session.jsonl", claudeJsonl())
        val detected = ChatImportSources.detect(file)
        assertNotNull(detected)
        assertEquals("claude_code", detected!!.adapter.id)

        val created = mutableListOf<JSONObject>()
        val report =
            ChatImportSources.import(file, "claude_code") { history ->
                created.add(history)
                true
            }
        assertEquals(1, report.imported)
        assertEquals(2, created[0].getJSONArray("messages").length())
    }

    @Test
    fun `Codex 压缩包逐会话累计加密推理降级`() {
        val encrypted = """{"type":"response_item","payload":{"role":"assistant","content":[{"encrypted_content":"AAAA"}]}}"""
        val rollout = "${codexJsonl()}\n$encrypted"
        val zip = zipOf("rollout-1.jsonl" to rollout, "rollout-2.jsonl" to rollout)
        val report = ChatImportSources.import(zip, "codex") { true }
        assertEquals(2, report.imported)
        assertEquals("2 段推理为加密内容，已跳过", report.degradations)
    }

    @Test
    fun `Claude Code 用户截图降级只计一次并进入报告`() {
        val screenshot = """{"message":{"role":"user","content":[{"type":"image","source":{"type":"base64","data":"AAAA"}}]}}"""
        val file = write("session.jsonl", "${claudeJsonl()}\n$screenshot")
        val report = ChatImportSources.import(file, "claude_code") { true }
        assertEquals(1, report.imported)
        assertEquals("1 个图片/附件未能导入，仅保留名称", report.degradations)
    }

    @Test
    fun `裸 Interchange 文档识别并导入`() {
        val file = write("session.interchange.json", interchangeDoc("Interchange 会话").toString())
        val detected = ChatImportSources.detect(file)
        assertNotNull(detected)
        assertEquals("interchange", detected!!.adapter.id)

        val created = mutableListOf<JSONObject>()
        val report =
            ChatImportSources.import(file, "interchange") { history ->
                created.add(history)
                true
            }
        assertEquals(1, report.imported)
        assertEquals("Interchange 会话", created[0].optString("title"))
    }

    @Test
    fun `bundle 指纹不符时拒绝导入并说明原因`() {
        val doc = interchangeDoc("被改过的会话").toString()
        val bundle =
            JSONObject()
                .put("payload", doc)
                // 故意写错指纹：半截或被改写的 bundle 导进去就是一段错误的历史。
                .put("sha256", "deadbeef")
        val file = write("broken.dshbundle.json", bundle.toString())
        val created = mutableListOf<JSONObject>()
        val report =
            ChatImportSources.import(file, "interchange") { history ->
                created.add(history)
                true
            }
        assertEquals(0, report.imported)
        assertTrue(created.isEmpty())
        assertTrue(report.reasons.any { it.contains("指纹") })
    }

    @Test
    fun `bundle 指纹正确时按正文导入`() {
        val doc = interchangeDoc("Bundle 会话").toString()
        val bundle =
            JSONObject()
                .put("payload", doc)
                .put("sha256", Interchange.sha256(doc))
        val file = write("ok.dshbundle.json", bundle.toString())
        val created = mutableListOf<JSONObject>()
        val report =
            ChatImportSources.import(file, "interchange") { history ->
                created.add(history)
                true
            }
        assertEquals(1, report.imported)
        assertEquals("Bundle 会话", created[0].optString("title"))
    }

    // ------------------------------------------------------------ 拒绝路径

    @Test
    fun `认不出的文件不返回识别结果`() {
        val file = write("random.txt", "hello world")
        assertNull(ChatImportSources.detect(file))
    }

    @Test
    fun `空文件不返回识别结果`() {
        assertNull(ChatImportSources.detect(write("empty.jsonl", "")))
    }

    @Test
    fun `ZIP 尾项读取超限仍报到截断后的总数`() {
        val zip =
            zipOf(
                "rollout-1.jsonl" to codexJsonl(),
                "rollout-2.jsonl" to "x".repeat(DeepSeekImport.MAX_HEAP_ENTRY_BYTES.toInt() + 1),
                "rollout-3.jsonl" to codexJsonl(),
            )
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(zip, "codex", limit = 2, onProgress = { done, total -> progress.add(done to total) }) { true }
        assertEquals(1, report.imported)
        assertEquals(1, report.skipped)
        assertEquals(listOf("rollout-2.jsonl：条目过大或读取失败"), report.reasons)
        assertEquals(listOf(1 to 2, 2 to 2), progress)
    }

    @Test
    fun `ZIP 全部跳过时坏 JSON 和空文档各上报一次进度`() {
        val zip =
            zipOf(
                "bad.interchange.json" to "{",
                "empty.interchange.json" to interchangeDoc("空").put("turns", JSONArray()).toString(),
            )
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(zip, "interchange", onProgress = { done, total -> progress.add(done to total) }) { true }
        assertEquals(0, report.imported)
        assertEquals(2, report.skipped)
        assertEquals(listOf("bad.interchange.json：JSON 无法解析", "empty.interchange.json：没有可导入的内容"), report.reasons)
        assertEquals(listOf(1 to 2, 2 to 2), progress)
    }

    @Test
    fun `ZIP 跳过后取消只统计尚未尝试的条目`() {
        val zip =
            zipOf(
                "ok.interchange.json" to interchangeDoc("已导入").toString(),
                "bad.interchange.json" to "{",
                "last.interchange.json" to interchangeDoc("未尝试").toString(),
            )
        val progress = mutableListOf<Pair<Int, Int>>()
        var checks = 0
        val report =
            ChatImportSources.import(
                zip,
                "interchange",
                onProgress = { done, total ->
                    progress.add(done to total)
                    if (done == 2) error("进度回调异常不应影响剩余数")
                },
                isCancelled = { ++checks == 3 },
            ) { true }
        assertEquals(1, report.imported)
        assertEquals(1, report.skipped)
        assertEquals(listOf("bad.interchange.json：JSON 无法解析", "已取消，剩余 1 个未导入"), report.reasons)
        assertEquals(listOf(1 to 3, 2 to 3), progress)
    }

    @Test
    fun `ZIP 首项之前取消不计进度也不算跳过`() {
        val zip = zipOf("bad.interchange.json" to "{")
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(
                zip,
                "interchange",
                onProgress = { done, total -> progress.add(done to total) },
                isCancelled = { true },
            ) { true }
        assertEquals(0, report.imported)
        assertEquals(0, report.skipped)
        assertEquals(listOf("已取消"), report.reasons)
        assertTrue(progress.isEmpty())
    }

    @Test
    fun `建会话失败时计入跳过而不是导入`() {
        val zip = zipOf("conversations.json" to conversationsJson(2).toString())
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(zip, "chatgpt", onProgress = { done, total -> progress.add(done to total) }) { false }
        assertEquals(listOf(1 to 2, 2 to 2), progress)
        assertEquals(0, report.imported)
        assertEquals(2, report.skipped)
    }

    @Test
    fun `取消后不再继续建会话`() {
        val zip = zipOf("conversations.json" to conversationsJson(3).toString())
        var calls = 0
        val report =
            ChatImportSources.import(
                zip,
                "chatgpt",
                // 第一个会话建完后取消：剩余两个必须停下，不能继续写。
                isCancelled = { calls >= 1 },
            ) {
                calls++
                true
            }
        assertEquals(1, calls)
        assertTrue(report.reasons.any { it.contains("已取消") })
    }

    @Test
    fun `裸 conversations_json 按数组长度计数而不是 1`() {
        // 一个文件里是整个数组。按 1 报会让确认页写「将导入 1 个会话」而实际导入 3 个。
        val file = write("conversations.json", conversationsJson(3).toString())
        val detected = ChatImportSources.detect(file)
        assertNotNull(detected)
        assertEquals("chatgpt", detected!!.adapter.id)
        assertEquals(3, detected.count)

        val created = mutableListOf<JSONObject>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val report =
            ChatImportSources.import(file, "chatgpt", onProgress = { done, total -> progress.add(done to total) }) { history ->
                created.add(history)
                true
            }
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)
        assertEquals(3, report.imported)
        assertEquals(3, created.size)
    }

    @Test
    fun `通用入口按内容识别暂存的 ChatGPT 裸 JSON 并沿用确认页的来源导入`() {
        // prepare 时 conversations.json 会被复制为 chat-import-*.zip，不能依赖扩展名。
        val file = write("chat-import-123.zip", conversationsJson(2).toString())
        val probe = ChatImportRunner.probePrepared(file)
        assertEquals(ChatImportRunner.Source.CHATGPT, probe.source)
        assertEquals("chatgpt", probe.adapterId)
        assertEquals(2, probe.count)
        val created = mutableListOf<JSONObject>()
        val report = ChatImportRunner.importPrepared(file, adapterId = probe.adapterId) { created.add(it) }
        assertEquals(probe.count, report.imported)
        assertEquals(listOf("会话 1", "会话 2"), created.map { it.getString("title") })
        assertEquals("答 2", created.last().getJSONArray("messages").getJSONObject(1).getString("content"))
    }

    @Test
    fun `裸 conversations_json 的条数也受上限约束`() {
        val file = write("conversations.json", conversationsJson(4).toString())
        val detected = ChatImportSources.detect(file, limit = 2)
        assertNotNull(detected)
        assertEquals(2, detected!!.count)
        assertEquals(4, detected.total)
    }

    // ------------------------------------------------------------ 来源路由

    @Test
    fun `DeepSeek 导出仍走专用路径且带上来源名`() {
        // 通用入口上线后 DeepSeek 不能被顺手归到「其他来源」：它的确认页标题
        // 与能力说明都取自 Probe，缺了这些会退回一个笼统的「聊天记录」。
        val zip =
            zipOf(
                "manifest.json" to
                    JSONObject()
                        .put("export_format_version", 3)
                        .put("app", "deepseek")
                        .toString(),
                "chat_session_index.json" to
                    JSONArray()
                        .put(JSONObject().put("id", "a").put("title", "A").put("updated_at", 2L))
                        .put(JSONObject().put("id", "b").put("title", "B").put("updated_at", 1L))
                        .toString(),
            )
        val probe = ChatImportRunner.probePrepared(zip)
        assertEquals(ChatImportRunner.Source.DEEPSEEK, probe.source)
        assertEquals(2, probe.count)
        assertEquals("deepseek", probe.adapterId)
        assertNotNull(probe.adapterTitle)
    }

    @Test
    fun `Coda 备份包在聊天导入里被识别出来并提示走备份导入`() {
        val zip =
            zipOf(
                "manifest.json" to
                    JSONObject()
                        .put("app", "coda")
                        .put("schema", 3)
                        .toString(),
            )
        val probe = ChatImportRunner.probePrepared(zip)
        assertEquals(ChatImportRunner.Source.CODA_BACKUP, probe.source)
    }

    // ------------------------------------------------------------ 来源映射

    @Test
    fun `注册表 id 映射到来源枚举`() {
        assertEquals(ChatImportRunner.Source.CHATGPT, ChatImportRunner.Source.ofAdapter("chatgpt"))
        assertEquals(ChatImportRunner.Source.CLAUDE_CODE, ChatImportRunner.Source.ofAdapter("claude_code"))
        assertEquals(ChatImportRunner.Source.DEEPSEEK, ChatImportRunner.Source.ofAdapter("deepseek"))
        assertEquals(ChatImportRunner.Source.UNKNOWN, ChatImportRunner.Source.ofAdapter("gemini_cli"))
        assertEquals(ChatImportRunner.Source.UNKNOWN, ChatImportRunner.Source.ofAdapter(null))
    }

    @Test
    fun `降级说明会出现在结果摘要里`() {
        val report =
            ChatImportRunner.Report(
                imported = 1,
                skipped = 0,
                reasons = emptyList(),
                degradations = "2 段推理为加密内容，已跳过",
            )
        assertTrue(report.summary().contains("加密内容"))
    }

    // ------------------------------------------------------------ 构造数据

    private fun conversationsJson(count: Int): JSONArray {
        val arr = JSONArray()
        for (i in 1..count) arr.put(chatgptConversation(i))
        return arr
    }

    private fun chatgptConversation(index: Int): JSONObject {
        val mapping = JSONObject()
        mapping.put(
            "n1",
            JSONObject().put(
                "message",
                JSONObject()
                    .put("author", JSONObject().put("role", "user"))
                    .put("content", JSONObject().put("parts", JSONArray().put("问 $index")))
                    .put("create_time", 1_700_000_000.0 + index),
            ),
        )
        mapping.put(
            "n2",
            JSONObject()
                .put("parent", "n1")
                .put(
                    "message",
                    JSONObject()
                        .put("author", JSONObject().put("role", "assistant"))
                        .put("content", JSONObject().put("parts", JSONArray().put("答 $index")))
                        .put("create_time", 1_700_000_001.0 + index),
                ),
        )
        return JSONObject()
            .put("id", "c$index")
            .put("title", "会话 $index")
            .put("mapping", mapping)
            .put("current_node", "n2")
    }

    private fun codexJsonl(): String =
        listOf(
            """{"timestamp":"2024-01-01T00:00:00Z","type":"session_meta","payload":{"thread_name":"Codex 会话"}}""",
            """{"timestamp":"2024-01-01T00:00:01Z","type":"response_item","payload":{"role":"user","content":[{"type":"text","text":"你好"}]}}""",
            """{"timestamp":"2024-01-01T00:00:02Z","type":"response_item","payload":{"role":"assistant","content":[{"type":"text","text":"在"}]}}""",
        ).joinToString("\n")

    private fun claudeJsonl(): String =
        listOf(
            """{"timestamp":"2024-01-01T00:00:00Z","sessionId":"s1","parentUuid":null,"message":{"role":"user","content":[{"type":"text","text":"你好"}]}}""",
            """{"timestamp":"2024-01-01T00:00:02Z","sessionId":"s1","parentUuid":"u1","message":{"role":"assistant","content":[{"type":"text","text":"在"}]}}""",
        ).joinToString("\n")

    private fun interchangeDoc(title: String): JSONObject =
        JSONObject()
            .put("interchange", 1)
            .put("title", title)
            .put(
                "turns",
                JSONArray().put(
                    JSONObject()
                        .put("user", "问题")
                        .put(
                            "steps",
                            JSONArray().put(
                                JSONObject().put(
                                    "blocks",
                                    JSONArray().put(JSONObject().put("type", "text").put("text", "回答")),
                                ),
                            ),
                        ),
                ),
            )

    private fun write(
        name: String,
        text: String,
    ): File = File(dir, name).apply { writeText(text) }

    private fun zipOf(vararg entries: Pair<String, String>): File {
        val file = File(dir, "pkg-${System.nanoTime()}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
