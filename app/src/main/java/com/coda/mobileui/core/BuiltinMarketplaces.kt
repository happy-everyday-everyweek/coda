package com.coda.mobileui.core

/**
 * 内置插件市场源。
 *
 * 内核插件加载器同时识别 `.zcode-plugin`、`.claude-plugin`、`.codex-plugin` 三种目录，
 * 市场清单同样识别 `.claude-plugin/marketplace.json`，因此 Claude Code 生态的市场源可以直接添加。
 * source 使用内核支持的 `owner/repo` 形式；aliases 用于判断该源是否已经在插件配置中。
 */
object BuiltinMarketplaces {
    /**
     * 把各种等价写法归一到 `owner/repo` 或裸别名。
     *
     * 用户配置里可能是 URL、ssh 形式、带 .git、查询串或尾斜杠。归一化后做精确比较，
     * 既不会把 fork 仓库误判成已添加，也不会漏掉这些等价写法（#209）。
     *
     * 顺序固定为：去协议 → 去 userinfo → 去主机（必要时）→ 去查询串与片段 →
     * 去尾部 `.git` → 去首尾斜杠（#866）。每步都只依赖上一步的结果，
     * 等价写法不会因为主机段、路径段的处理先后不同而被裁成不同结果。
     */
    fun normalize(raw: String): String {
        var v = raw.trim().lowercase()
        if (v.isEmpty()) return ""
        // 1) 协议前缀：https:// http:// ssh:// git://
        val scheme = v.indexOf("://")
        val hasScheme = scheme >= 0
        if (hasScheme) v = v.substring(scheme + 3)
        // 2) userinfo：ssh 的 git@host:owner/repo 与 https 的 user:pass@host/owner/repo
        val at = v.lastIndexOf('@')
        if (at >= 0) v = v.substring(at + 1)
        // 协议相对写法 //host/owner/repo 的前导斜杠
        v = v.trimStart('/')
        // 3) 主机段：有协议时首段一定是主机，无协议时只裁确实像主机的首段，避免把裸别名当成主机。
        v = stripHost(v, hasScheme)
        // 4) 查询串与片段不参与比较
        v = v.substringBefore('?').substringBefore('#')
        // 5) 去掉尾部 .git（尾斜杠先归一再判断，`x.git/` 与 `x.git` 才会一致）
        v = v.trim('/')
        if (v.endsWith(".git")) v = v.removeSuffix(".git")
        // 6) 去掉首尾斜杠
        return v.trim('/')
    }

    /**
     * 去掉协议与 userinfo 之后的主机段。
     *
     * 支持 `host/owner/repo`、`host:port/owner/repo` 与 scp 的 `host:owner/repo`。
     * 无协议时无法直接区分主机与 owner，只裁剪含 `.` 或 `localhost` 的首段；
     * 冒号形式按 scp 处理，冒号后就是路径，纯数字 owner 也不会被误当成端口。
     */
    private fun stripHost(
        v: String,
        hasScheme: Boolean,
    ): String {
        val colon = v.indexOf(':')
        if (colon >= 0) {
            val host = v.substring(0, colon)
            val rest = v.substring(colon + 1)
            val slash = rest.indexOf('/')
            // host:port/owner/repo —— 端口是纯数字且后面还跟着路径时，连端口一起裁。
            if (slash > 0 && rest.substring(0, slash).all { it.isDigit() } && (hasScheme || looksLikeHost(host))) {
                return rest.substring(slash + 1)
            }
            return rest
        }
        val slash = v.indexOf('/')
        if (slash > 0) {
            val host = v.substring(0, slash)
            if (hasScheme || looksLikeHost(host)) return v.substring(slash + 1)
        }
        return v
    }

    /** 无协议写法里，首段含 `.`（域名/IP）或是 `localhost` 时才当作主机名。 */
    private fun looksLikeHost(segment: String): Boolean = segment.contains('.') || segment == "localhost"

    data class Builtin(
        val source: String,
        val title: String,
        val summary: String,
        val aliases: List<String>,
    ) {
        /**
         * 该源是否已经配置。
         *
         * source 始终参与匹配（#210）：aliases 里不再手抄一份 source，
         * 否则改了 source 而忘了改别名就会静默漂移。
         */
        fun isConfigured(configured: List<CodaExtras.PluginMarketplace>): Boolean {
            val wanted = (aliases + source).map { normalize(it) }.filter { it.isNotEmpty() }.toSet()
            return configured.any { m ->
                normalize(m.id) in wanted || normalize(m.name) in wanted
            }
        }
    }

    /** Claude Code 官方插件市场：代码评审、提交工作流、插件开发工具等。 */
    val claudeCodeOfficial =
        Builtin(
            source = "anthropics/claude-code",
            title = "Claude Code 官方市场",
            summary = "Anthropic 官方插件：代码评审、提交工作流与插件开发工具",
            aliases = listOf("claude-code-plugins"),
        )

    /** 社区综合工作流市场，插件数量最多。 */
    val claudeCodeWorkflows =
        Builtin(
            source = "wshobson/agents",
            title = "Claude Code Workflows",
            summary = "社区综合市场：开发、测试、安全与运维工作流插件",
            aliases = listOf("claude-code-workflows"),
        )

    /** Anthropic 官方技能市场：文档处理、示例技能与 Claude API 文档。 */
    val anthropicSkills =
        Builtin(
            source = "anthropics/skills",
            title = "Anthropic 官方技能",
            summary = "Anthropic 官方技能：Excel、Word、PPT、PDF 处理与 API 文档",
            aliases = listOf("anthropic-agent-skills"),
        )

    /** 内置的全部市场源，按推荐顺序排列。 */
    val all: List<Builtin> = listOf(claudeCodeOfficial, claudeCodeWorkflows, anthropicSkills)
}
