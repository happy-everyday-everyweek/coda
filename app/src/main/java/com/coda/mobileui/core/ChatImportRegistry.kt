package com.coda.mobileui.core

/**
 * 来源适配器注册表（#734）。
 *
 * 每接一个平台不再改一次备份入口：入口按注册表逐个 probe，命中即走对应导入器，
 * 全部未命中时列出各适配器放弃的原因，而不是只说一句「不支持」。
 *
 * ## 三级探测
 *
 * 显式格式 > 内容标记 > 解析器试读，与参考实现一致。
 * 试读只看前 64KB（[HEAD_BYTES]），不为了判类型把整个大文件读进内存。
 *
 * ## 能力矩阵
 *
 * 每个适配器都要说清「这个源有什么、没有什么」。缺失是源固有有损，
 * 不是导入器缺陷——用户看到「Claude Code 有工具结果、ChatGPT 没有」
 * 才不会以为是导入坏了。
 */
internal object ChatImportRegistry {
    /** 试读字节上限。 */
    const val HEAD_BYTES = 64 * 1024

    // 适配器 id。字面量散落在识别、收集、解析、来源映射好几处，改一处漏一处
    // 就会变成「界面显示 N 条、实际导进 0 条」——集中在这里，编译器帮着对。
    const val ADAPTER_DEEPSEEK = "deepseek"
    const val ADAPTER_CHATGPT = "chatgpt"
    const val ADAPTER_CODEX = "codex"
    const val ADAPTER_CLAUDE_CODE = "claude_code"
    const val ADAPTER_INTERCHANGE = "interchange"

    /**
     * 一个来源适配器。
     *
     * @param markers 包内出现任一即命中（文件名或路径片段）。
     * @param headMarkers 试读文本里出现任一即命中。
     * @param capability 面向用户的能力说明：这个源能带过来什么。
     */
    data class Adapter(
        val id: String,
        val title: String,
        val capability: String,
        val markers: List<String>,
        val headMarkers: List<String>,
        val rejectReason: String,
    )

    private val adapters =
        listOf(
            Adapter(
                id = ADAPTER_DEEPSEEK,
                title = "DeepSeek 官网导出",
                capability = "正文与思考内容；联网搜索降级为文本行；图片暂不导入",
                markers = listOf("chat_session_index.json"),
                headMarkers = listOf("\"export_format_version\""),
                rejectReason = "没有 chat_session_index.json，也不是 v3 导出结构",
            ),
            Adapter(
                id = ADAPTER_CHATGPT,
                title = "ChatGPT 官方导出",
                capability = "正文与时间；mapping DAG 只取主链，其余分支折叠；无工具结果",
                markers = listOf("conversations.json"),
                headMarkers = listOf("\"mapping\"", "\"current_node\""),
                rejectReason = "没有 conversations.json，也没有 mapping/current_node 结构",
            ),
            Adapter(
                id = ADAPTER_CODEX,
                title = "Codex 转录",
                capability = "正文与工具调用；encrypted_content 密文推理跳过并计数",
                markers = listOf("rollout-", ".codex/sessions/"),
                headMarkers = listOf("\"session_meta\"", "\"encrypted_content\""),
                rejectReason = "不是 rollout-*.jsonl，也没有 session_meta 事件",
            ),
            Adapter(
                id = ADAPTER_CLAUDE_CODE,
                title = "Claude Code 转录",
                capability = "正文、推理、工具调用与结果、base64 截图（截图降级为占位）",
                // 只认 .claude/projects 路径，不认裸 .jsonl：Codex 的 rollout 也是 .jsonl，
                // 用扩展名判会把 Codex 转录误认成 Claude Code。
                markers = listOf(".claude/projects/"),
                headMarkers = listOf("\"parentUuid\""),
                rejectReason = "不是 .claude/projects 下的 JSONL，也没有 parentUuid 事件链",
            ),
            Adapter(
                id = ADAPTER_INTERCHANGE,
                title = "Interchange v1 文档 / bundle",
                capability = "按文档声明的内容块导入；bundle 需双层 sha256 校验通过",
                markers = listOf(".dshbundle.json", ".interchange.json"),
                headMarkers = listOf("\"interchange\""),
                rejectReason = "没有 interchange 版本声明，也不是 .dshbundle.json",
            ),
        )

    /** 已实现的适配器。 */
    fun all(): List<Adapter> = adapters

    /** 按 id 取适配器；未登记的 id 返回 null。 */
    fun byId(id: String?): Adapter? = adapters.firstOrNull { it.id == id }

    /**
     * 第二批来源：只在注册表预留，本期不实现。
     *
     * 单独列出来而不是混进 [all]：用户选了却导不了比看不到更糟。
     */
    fun reserved(): List<String> =
        listOf("gemini_cli", "opencode", "kimi_cli", "cursor", "cherry_studio", "doubao")

    /**
     * 三级探测。
     *
     * 显式格式优先（用户明确指定就不猜），其次内容标记，最后试读。
     * 同一级里按注册顺序取第一个命中，顺序即优先级。
     */
    fun probe(
        explicitFormat: String?,
        entryNames: List<String>,
        head: String,
    ): Adapter? {
        explicitFormat?.trim()?.lowercase()?.let { want ->
            // 显式指定但未注册：直接按 null 拒绝，不降级到内容猜测——
            // 静默选错导入器比明确报「不识别」更糟。
            return adapters.firstOrNull { it.id == want }
        }
        adapters.firstOrNull { a -> a.markers.any { m -> entryNames.any { it.contains(m) } } }?.let { return it }
        // 按字节而不是字符截断（OCR #822）：多字节内容下 take(HEAD_BYTES)
        // 实际放进来的字节数远超文档说的 64KB 预算。只转一次并复用，
        // head 是试读内容可能很大，为测大小与为截断各转一遍是双倍分配。
        val bytes = head.toByteArray(Charsets.UTF_8)
        val prefix =
            if (bytes.size <= HEAD_BYTES) {
                head
            } else {
                String(bytes, 0, HEAD_BYTES, Charsets.UTF_8)
            }
        return adapters.firstOrNull { a -> a.headMarkers.any { prefix.contains(it) } }
    }

    /**
     * 全部未命中时，逐个说明为什么放弃——比一句「不支持」有用得多。
     *
     * 无参版本（OCR #822）：旧签名两个参数都没用到，是死参数。
     * 注册表目前是 #734 的分期基建，生产入口仍走 ChatImportRunner 的
     * DeepSeek/Coda 硬编码识别；接入注册表时再按命中情况细化原因。
     */
    fun rejectReasons(): List<String> = adapters.map { "${it.title}：${it.rejectReason}" }

    @Deprecated("参数从未被使用，改用无参版本", ReplaceWith("rejectReasons()"))
    fun rejectReasons(
        entryNames: List<String>,
        head: String,
    ): List<String> = rejectReasons()
}
