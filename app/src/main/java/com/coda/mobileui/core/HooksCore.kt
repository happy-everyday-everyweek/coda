package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 钩子数据层：与内核一致的配置发现、信任摘要（sha256）计算、信任授予与本地编辑。
 *
 * 发现规则（复刻内核 workspace-hook-config）：项目源从工作区目录向上收集到最近的 .git（含），
 * 每级候选文件为 zcode.json 与 .zcode/config.json（固定顺序）；用户源为 HOME/.zcode/cli/config.json。
 * 信任摘要算法（复刻内核 workspace-hook-digest）：JSON.stringify 后的 sha256 十六进制。
 */
object HooksCore {
    val EVENT_NAMES =
        listOf(
            "SessionStart",
            "UserPromptSubmit",
            "PreToolUse",
            "PermissionRequest",
            "PostToolUse",
            "PostToolUseFailure",
            "Stop",
        )

    val EVENT_LABELS: Map<String, String> =
        mapOf(
            "SessionStart" to "会话开始",
            "UserPromptSubmit" to "提交消息",
            "PreToolUse" to "工具调用前",
            "PermissionRequest" to "权限请求",
            "PostToolUse" to "工具调用后",
            "PostToolUseFailure" to "工具调用失败",
            "Stop" to "回合结束",
        )

    // ------------------------------------------------------------ 数据结构

    class HookSource(
        val canonicalPath: String,
        val relPath: String,
        val discoveryOrder: Int,
        val configFileKind: String,
        val explicit: Boolean,
        val editable: Boolean,
        val hooks: JSONObject,
    )

    class RuntimeRoot(
        val enabled: Boolean,
        val timeoutMs: Long,
        val maxOutputBytes: Long,
    )

    class HookEntry(
        val source: HookSource,
        val event: String,
        val matcher: String?,
        val matcherIndex: Int,
        val hookIndex: Int,
        val hook: JSONObject,
        val sourceRootEnabled: Boolean,
        val declarationEnabled: Boolean,
        val runtimeHooksEnabled: Boolean,
        val declarationDigest: String,
    ) {
        val command: String get() = hook.optString("command")
        val configuredEnabled: Boolean
            get() = sourceRootEnabled && declarationEnabled && runtimeHooksEnabled
    }

    class Snapshot(
        val workspacePath: String,
        val projectSources: List<HookSource>,
        val userSource: HookSource?,
        val runtimeRoot: RuntimeRoot,
        val entries: List<HookEntry>,
        val userEntries: List<HookEntry>,
        val bundleDigest: String?,
        val errors: List<String>,
    )

    // ------------------------------------------------------------ 发现

    fun discover(
        workspacePath: String,
        home: File,
    ): Snapshot {
        val wp = normalize(workspacePath)
        val errors = mutableListOf<String>()
        val projectSources = mutableListOf<HookSource>()
        // 项目来源没有「显式指定」入口（用户来源才是 explicit），
        // refs 不再携带恒为 false 的 explicit 标志。
        val refs = mutableListOf<String>()
        for (dir in projectConfigDirs(wp)) {
            refs += File(dir, "zcode.json").absolutePath
            refs += File(dir, ".zcode/config.json").absolutePath
        }
        val seen = mutableSetOf<String>()
        // 内核按「去重且存在」的候选列表下标赋 discoveryOrder（for (const [discoveryOrder, ref]
        // of refs.entries())），与文件是否含 hooks、是否解析成功都无关。用 projectSources.size
        // 会在跳过前置候选时整体错位，导致声明/包摘要与内核不一致、已授予的信任静默失效。
        var discoveryOrder = 0
        // 相对路径的基准必须和 path 用同一套规范化：path 已经解析过符号链接，基准却只有
        // 词法规范化时，/sdcard 与 /storage/emulated/0 这类等价写法会算出 ../.. 的假路径，
        // 摘要随之分叉（内核两侧都走 resolve，天然在同一套写法里）。
        val relBase = canonicalWorkspace(wp)
        for (rawPath in refs) {
            // 身份用 canonical 路径：符号链接与 ./ ../ 等价拼写不再被当成两个文件。
            val path = canonicalFile(File(rawPath))
            if (!seen.add(path)) continue
            val f = File(path)
            if (!f.exists()) continue
            val order = discoveryOrder++
            val parsed =
                try {
                    JSONObject(f.readText())
                } catch (_: Throwable) {
                    errors += "无法读取 $path"
                    continue
                }
            val hooksRaw = parsed.opt("hooks") ?: continue
            val hooks = parseHooksConfig(hooksRaw)
            if (hooks == null) {
                errors += "配置不符合 hooks 结构: $path"
                continue
            }
            val rel = relativePath(relBase, path)
            val kind = if (File(path).name == "zcode.json") "zcode.json" else ".zcode/config.json"
            projectSources +=
                HookSource(
                    canonicalPath = path,
                    relPath = rel.ifEmpty { File(path).name },
                    discoveryOrder = order,
                    configFileKind = kind,
                    explicit = false,
                    editable = path == canonicalFile(File(File(wp, ".zcode"), "config.json")),
                    hooks = hooks,
                )
        }

        var userSource: HookSource? = null
        val userFile = File(home, ".zcode/cli/config.json")
        if (userFile.exists()) {
            // 用户来源与项目来源同一套错误处理：解析失败/结构非法都要进 errors，
            // 静默吞掉会让用户自定义 hooks 无声消失且无从排查。
            try {
                val parsed = JSONObject(userFile.readText())
                val hooksRaw = parsed.opt("hooks")
                if (hooksRaw != null) {
                    val hooks = parseHooksConfig(hooksRaw)
                    if (hooks != null) {
                        userSource =
                            HookSource(
                                canonicalPath = canonicalFile(userFile),
                                relPath = userFile.name,
                                discoveryOrder = 0,
                                configFileKind = "explicit",
                                explicit = true,
                                editable = true,
                                hooks = hooks,
                            )
                    } else {
                        errors += "hooks structure invalid: ${userFile.absolutePath}"
                    }
                }
            } catch (e: Exception) {
                errors += "cannot read ${userFile.absolutePath}: ${e.message}"
            }
        }

        val runtimeRoot = resolveRuntimeRoot(userSource?.hooks, projectSources)
        val entries = mutableListOf<HookEntry>()
        for (s in projectSources) entries += buildEntries(s, runtimeRoot)
        val userEntries = mutableListOf<HookEntry>()
        if (userSource != null) userEntries += buildEntries(userSource, runtimeRoot)

        val bundleDigest =
            if (entries.isEmpty()) {
                null
            } else {
                sha256(jsStringify(bundlePayload(projectSources, entries)))
            }

        return Snapshot(
            workspacePath = wp,
            projectSources = projectSources,
            userSource = userSource,
            runtimeRoot = runtimeRoot,
            entries = entries,
            userEntries = userEntries,
            bundleDigest = bundleDigest,
            errors = errors,
        )
    }

    /** 授予一个声明的持久信任；回调运行在调用线程（协议回调线程）。 */
    fun grant(
        rt: CoreRuntime,
        workspacePath: String,
        bundleDigest: String,
        declarationDigest: String,
        cb: (Boolean, String?) -> Unit,
    ) {
        val params =
            JSONObject()
                .put(
                    "workspace",
                    JSONObject()
                        .put("workspacePath", workspacePath)
                        // OCR #819：内核的存储身份取 workspaceIdentity ?: resolve(workspacePath)
                        // （词法 resolve），不看 workspaceKey；server.ts 又拿 workspaceKey 当
                        // grantedWorkspaceKey 去通知按词法键登记的会话。canonical key 配 raw
                        // path 两头都对不上。显式给 workspaceIdentity（schema 支持），
                        // workspaceKey 保持与 workspacePath 一致，通知不丢。
                        .put("workspaceIdentity", canonicalWorkspace(workspacePath))
                        .put("workspaceKey", workspacePath),
                ).put("bundleDigest", bundleDigest)
                .put("hookDeclarationDigest", declarationDigest)
        rt.call("workspace/hooks/trustGrant", params) { ok, body ->
            if (!ok) {
                cb(false, body.optString("message").ifEmpty { "请求失败" })
            } else {
                val accepted = body.optBoolean("accepted", false)
                cb(accepted, if (accepted) null else body.optString("reasonCode").ifEmpty { "未接受" })
            }
        }
    }

    /** 读取已信任摘要集合（trust store）。 */
    fun readTrustedDigests(
        workspaceKey: String,
        home: File,
    ): Set<String> {
        return try {
            val trustFile = trustStoreFile(home)
            if (!trustFile.exists()) return emptySet()
            val root = JSONObject(trustFile.readText())
            val records = root.optJSONArray("records") ?: return emptySet()
            val wanted = canonicalWorkspace(workspaceKey)
            val out = mutableSetOf<String>()
            for (i in 0 until records.length()) {
                val r = records.optJSONObject(i) ?: continue
                // 两侧都规范化再比：历史记录里可能存的是带尾斜杠或符号链接的写法。
                if (canonicalWorkspace(r.optString("workspaceIdentity")) == wanted) {
                    val d = r.optString("hookDeclarationDigest")
                    // 内核 schema 是 ^[a-f0-9]{64}$；只校验长度会把大写/非十六进制的
                    // 脏数据当成已信任展示，而执行层永远拒绝。
                    if (SHA256_HEX.matches(d)) out += d
                }
            }
            out
        } catch (_: Exception) {
            // 只兜运行期异常（IO/解析）；Error 不应被静默吞掉。
            // 内核把读不出的 store 判 corrupt 并 fail-closed，这里没有 corrupt 出口，
            // 返回空集与之同为 fail-closed。
            emptySet()
        }
    }

    private fun trustStoreFile(home: File): File {
        val configured =
            try {
                val cfg = File(home, ".zcode/cli/config.json")
                if (cfg.exists()) {
                    JSONObject(cfg.readText())
                        .optJSONObject("storage")
                        ?.optString("dir")
                        ?.trim()
                        .orEmpty()
                } else {
                    ""
                }
            } catch (_: Throwable) {
                ""
            }
        val storageRoot =
            when {
                configured.isEmpty() -> File(home, ".zcode")
                configured.startsWith("~/") -> File(home, configured.substring(2))
                configured.startsWith("/") -> File(configured)
                else -> File(home, configured)
            }
        return File(storageRoot, "security/workspace-hook-trust-v1.json")
    }

    // ------------------------------------------------------------ 编辑（仅工作区 .zcode/config.json）

    /** 添加一个 command 钩子；返回 null 表示成功。 */
    fun addHook(
        workspacePath: String,
        event: String,
        matcher: String?,
        command: String,
        timeoutMs: Long?,
    ): String? {
        if (!EVENT_NAMES.contains(event)) return "无效的事件: $event"
        if (command.isBlank()) return "命令不能为空"
        return synchronized(writeLock) {
            val f = File(File(canonicalWorkspace(workspacePath), ".zcode"), "config.json")
            val root =
                if (f.exists()) {
                    try {
                        JSONObject(f.readText())
                    } catch (_: Throwable) {
                        return "现有配置 JSON 解析失败"
                    }
                } else {
                    JSONObject()
                }
            // 已有节点类型不对时必须报错：直接换成新对象会把用户原有的钩子配置静默丢掉。
            val hooks =
                root.optJSONObject("hooks")
                    ?: if (root.has("hooks")) return "结构异常: hooks 不是对象" else JSONObject().also { root.put("hooks", it) }
            val events =
                hooks.optJSONObject("events")
                    ?: if (hooks.has("events")) return "结构异常: events 不是对象" else JSONObject().also { hooks.put("events", it) }
            val arr =
                events.optJSONArray(event)
                    ?: if (events.has(event)) return "结构异常: 事件 $event 不是数组" else JSONArray().also { events.put(event, it) }
            var target: JSONObject? = null
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                if (m.optString("matcher").takeIf { it.isNotEmpty() } == matcher) {
                    target = m
                    break
                }
            }
            if (target == null) {
                target = JSONObject()
                if (matcher != null && matcher.isNotEmpty()) target.put("matcher", matcher)
                target.put("hooks", JSONArray())
                arr.put(target)
            }
            val hooksArr = target.optJSONArray("hooks")
            if (hooksArr == null) return "结构异常: 事件分组缺少 hooks 数组"
            val h = JSONObject().put("type", "command").put("command", command.trim())
            if (timeoutMs != null && timeoutMs > 0) h.put("timeoutMs", timeoutMs)
            hooksArr.put(h)
            writeConfigAtomic(f, root)
        }
    }

    /**
     * 删除一个钩子（按来源文件与索引定位）；返回 null 表示成功。
     *
     * 可写范围只认 [Snapshot] 里已发现且声明可编辑的来源：早前按「父目录形状是
     * .zcode 或 .zcode/cli」判断，任意目录下的同名文件都算合法，而 discover 能列出的
     * zcode.json 项目源反被拒绝（#865）。路径形状不构成能力声明，快照才是。
     */
    fun removeHook(
        snapshot: Snapshot,
        sourcePath: String,
        event: String,
        matcherIndex: Int,
        hookIndex: Int,
    ): String? {
        if (matcherIndex < 0 || hookIndex < 0) return "索引越界"
        return synchronized(writeLock) {
            val f =
                try {
                    File(sourcePath).canonicalFile
                } catch (_: Throwable) {
                    return "路径无效"
                }
            // 身份比较必须和 discover 一致（canonical），否则 ./ ../ 或符号链接的等价写法
            // 会被判成「不在快照里」而误拒合法来源。
            if (!f.exists()) return "文件不存在"
            val source = discoveredSource(snapshot, f.path)
            if (source == null) return "只允许修改已发现的 hooks 配置源"
            // discover 能列出但声明为只读的来源（如项目里的 zcode.json）仍不可写：
            // 拒绝理由要指向「来源只读」这个能力声明，而不是「文件不存在于快照」。
            if (!source.editable) return "该来源只读，无法修改"
            val root =
                try {
                    JSONObject(f.readText())
                } catch (_: Throwable) {
                    return "JSON 解析失败"
                }
            val hooks = root.optJSONObject("hooks") ?: return "没有 hooks 段"
            val events = hooks.optJSONObject("events") ?: return "没有 events 段"
            val arr = events.optJSONArray(event) ?: return "事件不存在"
            if (matcherIndex >= arr.length()) return "索引越界"
            val m = arr.optJSONObject(matcherIndex) ?: return "结构异常"
            val hs = m.optJSONArray("hooks") ?: return "结构异常"
            if (hookIndex >= hs.length()) return "索引越界"
            hs.remove(hookIndex)
            if (hs.length() == 0) arr.remove(matcherIndex)
            writeConfigAtomic(f, root)
        }
    }

    /**
     * 快照里与 [canonicalPath] 同一身份的来源；找不到表示它不在 discover 的发现范围内。
     *
     * 「能不能写」只看这份数据：discover 列出的项目源与 HOME 下的用户源，
     * 校验与能力声明共用同一套来源，不再各自维护一条路径形状规则（#865）。
     */
    private fun discoveredSource(
        snapshot: Snapshot,
        canonicalPath: String,
    ): HookSource? =
        (snapshot.projectSources + listOfNotNull(snapshot.userSource))
            .firstOrNull { it.canonicalPath == canonicalPath }

    /** 配置文件的读改写共用一把锁，避免两次编辑各自基于旧快照写回、互相覆盖。 */
    private val writeLock = Any()

    /**
     * 原子写配置：同目录临时文件 + 改名，读者要么看到旧内容、要么看到完整新内容。
     * 失败时返回错误文本，绝不回退成直接覆盖目标文件。
     */
    private fun writeConfigAtomic(
        f: File,
        root: JSONObject,
    ): String? =
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + "." + System.nanoTime() + ".tmp")
            try {
                tmp.writeText(root.toString(2))
                if (!tmp.renameTo(f)) {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
            null
        } catch (t: Throwable) {
            "写入失败: ${t.message ?: t.javaClass.simpleName}"
        }

    // ------------------------------------------------------------ 内部实现

    private fun normalize(p: String): String {
        var s = p.trim().replace('\\', '/')
        while (s.length > 1 && s.endsWith('/')) s = s.dropLast(1)
        return s
    }

    /**
     * 工作区标识的唯一入口。
     *
     * 授予信任时写进 `workspaceKey`、后续查找比较 `workspaceIdentity` 都必须走这里，
     * 否则尾部斜杠、反斜杠或符号链接的等价写法会让已授予的信任静默失效。
     */
    /** 文件身份：解析符号链接与 ./ ../；失败退回 absolutePath。 */
    private fun canonicalFile(f: File): String =
        try {
            f.canonicalPath
        } catch (_: Exception) {
            f.absolutePath
        }

    private fun canonicalWorkspace(path: String): String {
        val trimmed = normalize(path)
        if (trimmed.isEmpty()) return trimmed
        return try {
            File(trimmed).canonicalPath
        } catch (_: Throwable) {
            trimmed
        }
    }

    /** 从工作区目录向上直到含 .git 的目录（含）；无 .git 时仅工作区自身。祖先在前。 */
    private fun projectConfigDirs(start: String): List<String> {
        val dirs = mutableListOf<String>()
        var cur = start
        while (true) {
            dirs.add(cur)
            if (File(cur, ".git").exists()) {
                return dirs.reversed()
            }
            val parent = File(cur).parent?.replace('\\', '/') ?: break
            if (parent == cur || parent.isEmpty()) break
            cur = parent
        }
        return listOf(start)
    }

    private fun relativePath(
        base: String,
        target: String,
    ): String {
        val b = normalize(base).split('/').filter { it.isNotEmpty() }
        val t = normalize(target).split('/').filter { it.isNotEmpty() }
        var i = 0
        while (i < b.size && i < t.size && b[i] == t[i]) i++
        val parts = mutableListOf<String>()
        repeat(b.size - i) { parts += ".." }
        parts += t.subList(i, t.size)
        return parts.joinToString("/")
    }

    /** 宽松解析 hooks 配置（events 结构）；结构不合法返回 null。 */
    private fun parseHooksConfig(raw: Any?): JSONObject? {
        val o = raw as? JSONObject ?: return null
        // 内核 workspaceHooksConfigSchema 里 enabled 必须是布尔：放行字符串/数字会让
        // 内核整体拒收的声明仍参与摘要，信任判断随之分叉。
        if (o.has("enabled") && o.opt("enabled") !is Boolean) return null
        // events 缺省合法（内核 optional）；但存在却不是对象时内核会整体拒收，
        // 不能把它当成「没有事件」静默返回一个空来源。
        val events =
            o.optJSONObject("events")
                ?: if (o.has("events")) return null else return o
        for (k in events.keys()) {
            // 内核 events 是 strict 对象，未知事件名直接判非法；静默丢弃会让用户
            // 写错事件名时钩子无声消失，还留下与内核不一致的部分摘要。
            if (!EVENT_NAMES.contains(k)) return null
            val arr = events.optJSONArray(k) ?: return null
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: return null
                val hs = m.optJSONArray("hooks") ?: return null
                for (j in 0 until hs.length()) {
                    val h = hs.optJSONObject(j) ?: return null
                    val t = h.optString("type")
                    if (t != "command" && t != "process") return null
                    // 内核 command 是 z.string().min(1)：空串/非字符串都判非法。
                    val command = h.opt("command")
                    if (command !is String || command.isEmpty()) return null
                    if (h.has("enabled") && h.opt("enabled") !is Boolean) return null
                }
            }
        }
        return o
    }

    private fun resolveRuntimeRoot(
        userHooks: JSONObject?,
        sources: List<HookSource>,
    ): RuntimeRoot {
        var enabled = false
        var timeoutMs = 60_000L
        var maxOutputBytes = 32_768L
        val roots = mutableListOf<JSONObject?>()
        roots += userHooks
        for (s in sources) roots += s.hooks
        for (r in roots) {
            if (r == null) continue
            if (r.has("enabled") && r.optBoolean("enabled")) enabled = true
            // 内核用 Math.max(1, Math.round(timeoutMs))：小数要四舍五入而不是截断，
            // 否则 timeoutMs: 60000.7 会解析出 60000，摘要与内核不一致。
            if (r.has("timeoutMs") && !r.isNull("timeoutMs")) {
                timeoutMs = Math.round(r.optDouble("timeoutMs", timeoutMs.toDouble()))
            }
            if (r.has("maxOutputBytes") && !r.isNull("maxOutputBytes")) {
                maxOutputBytes = Math.round(r.optDouble("maxOutputBytes", maxOutputBytes.toDouble()))
            }
        }
        return RuntimeRoot(enabled, Math.max(1L, timeoutMs), Math.max(1L, maxOutputBytes))
    }

    private fun buildEntries(
        source: HookSource,
        rr: RuntimeRoot,
    ): List<HookEntry> {
        val out = mutableListOf<HookEntry>()
        val events = source.hooks.optJSONObject("events") ?: return out
        val sourceRootEnabled = source.hooks.optBoolean("enabled", true)
        for (event in EVENT_NAMES) {
            val arr = events.optJSONArray(event) ?: continue
            for (mi in 0 until arr.length()) {
                val m = arr.optJSONObject(mi) ?: continue
                val matcher = m.optString("matcher").takeIf { it.isNotEmpty() }
                val hs = m.optJSONArray("hooks") ?: continue
                for (hi in 0 until hs.length()) {
                    val h = hs.optJSONObject(hi) ?: continue
                    val declarationEnabled = h.optBoolean("enabled", true)
                    val digest =
                        sha256(
                            jsStringify(
                                declarationPayload(source, event, matcher, mi, hi, h, rr),
                            ),
                        )
                    out +=
                        HookEntry(
                            source = source,
                            event = event,
                            matcher = matcher,
                            matcherIndex = mi,
                            hookIndex = hi,
                            hook = h,
                            sourceRootEnabled = sourceRootEnabled,
                            declarationEnabled = declarationEnabled,
                            runtimeHooksEnabled = rr.enabled,
                            declarationDigest = digest,
                        )
                }
            }
        }
        return out
    }

    private fun declarationPayload(
        source: HookSource,
        event: String,
        matcher: String?,
        matcherIndex: Int,
        hookIndex: Int,
        hook: JSONObject,
        rr: RuntimeRoot,
    ): List<Any?> =
        listOf(
            "workspace-hook-declaration",
            1,
            source.relPath,
            source.discoveryOrder,
            event,
            matcher,
            matcherIndex,
            hookIndex,
            executionPayload(hook),
            resolveTimeoutMs(hook, rr.timeoutMs),
            rr.maxOutputBytes,
        )

    private fun executionPayload(hook: JSONObject): List<Any?> =
        if (hook.optString("type") == "process") {
            listOf("process", hook.optString("command"), argsList(hook))
        } else {
            val shellRaw = if (hook.has("shell")) hook.get("shell") else null
            val shellPayload: List<Any?> =
                when {
                    hook.isNull("shell") || shellRaw == null -> listOf("unset")
                    shellRaw == true -> listOf("true")
                    shellRaw is String -> listOf("string", shellRaw)
                    else -> listOf("unset")
                }
            val async = hook.has("async") && !hook.isNull("async") && hook.optBoolean("async")
            listOf("command", hook.optString("command"), async, shellPayload)
        }

    private fun argsList(hook: JSONObject): List<String> {
        val a = hook.optJSONArray("args") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until a.length()) out += a.optString(i)
        return out
    }

    private fun resolveTimeoutMs(
        hook: JSONObject,
        defaultMs: Long,
    ): Long {
        val direct = if (hook.has("timeoutMs") && !hook.isNull("timeoutMs")) hook.get("timeoutMs") else null
        val raw: Double =
            when {
                direct is Number -> direct.toDouble()

                hook.optString("type") == "command" && hook.has("timeout") && !hook.isNull("timeout") &&
                    hook.get("timeout") is Number -> (hook.get("timeout") as Number).toDouble() * 1000.0

                else -> defaultMs.toDouble()
            }
        return Math.max(1L, Math.round(raw))
    }

    private fun bundlePayload(
        sources: List<HookSource>,
        entries: List<HookEntry>,
    ): List<Any?> =
        listOf(
            "workspace-hook-bundle",
            1,
            sources.map { s ->
                listOf<Any?>(
                    s.relPath,
                    s.discoveryOrder,
                    s.configFileKind,
                    s.explicit,
                    optValue(s.hooks, "enabled"),
                    optValue(s.hooks, "timeoutMs"),
                    optValue(s.hooks, "maxOutputBytes"),
                )
            },
            entries.map { e ->
                listOf<Any?>(
                    e.declarationDigest,
                    e.sourceRootEnabled,
                    e.declarationEnabled,
                    e.runtimeHooksEnabled,
                    e.configuredEnabled,
                )
            },
        )

    private fun optValue(
        o: JSONObject,
        key: String,
    ): List<Any?> {
        if (!o.has(key) || o.isNull(key)) return listOf("unset")
        val v = o.get(key)
        return when (v) {
            is Boolean -> {
                listOf("set", v)
            }

            is Number -> {
                val d = v.toDouble()
                val l = d.toLong()
                if (d == l.toDouble()) listOf("set", l) else listOf("set", d)
            }

            else -> {
                listOf("set", v.toString())
            }
        }
    }

    // ------------------------------------------------------------ JS 兼容序列化与摘要

    /** 复刻 JSON.stringify 的确定性输出（本场景全部为字符串/数字/布尔/null/数组）。 */
    private fun jsStringify(v: Any?): String =
        when (v) {
            null -> "null"
            is String -> jsQuote(v)
            is Boolean -> if (v) "true" else "false"
            is Int -> v.toString()
            is Long -> v.toString()
            is Double -> jsNumber(v)
            is List<*> -> v.joinToString(",", "[", "]") { jsStringify(it) }
            else -> jsQuote(v.toString())
        }

    /**
     * 与 JS Number.prototype.toString 对齐的数字格式化：
     * 安全整数范围内（|v| < 2^53）的整数值输出整数字面量；超出后 JS 走指数形式，
     * toLong() 会饱和成 Long.MAX_VALUE 丢信息。小数用 BigDecimal 去掉多余零，
     * 指数阈值（1e-6 / 1e21）与符号（e+21）按 JS 规则改写。
     */
    internal fun jsNumber(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return "null"
        if (v == Math.floor(v) && kotlin.math.abs(v) < 9.007199254740992E15) {
            return v.toLong().toString()
        }
        val bd = java.math.BigDecimal(v.toString()).stripTrailingZeros()
        val abs = kotlin.math.abs(v)
        if (abs != 0.0 && (abs < 1e-6 || abs >= 1e21)) {
            // OCR #819：unscaledValue 自带负号，直接再拼 "-" 会得到 "--1e-7"，
            // 多位尾数还会切出 "--.5e-7"。先取绝对值构造尾数，符号最后统一加。
            var mantissa = bd.unscaledValue().abs().toString()
            val exp = bd.precision() - bd.scale() - 1
            if (mantissa.length > 1) {
                mantissa = mantissa[0] + "." + mantissa.substring(1).trimEnd('0')
                mantissa = mantissa.trimEnd('.')
            }
            if (v < 0) mantissa = "-$mantissa"
            val sign = if (exp >= 0) "+" else ""
            return mantissa + "e" + sign + exp
        }
        return bd.toPlainString()
    }

    private fun jsQuote(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> {
                    sb.append("\\\"")
                }

                '\\' -> {
                    sb.append("\\\\")
                }

                '\n' -> {
                    sb.append("\\n")
                }

                '\r' -> {
                    sb.append("\\r")
                }

                '\t' -> {
                    sb.append("\\t")
                }

                '\b' -> {
                    sb.append("\\b")
                }

                '\u000C' -> {
                    sb.append("\\f")
                }

                else -> {
                    if (ch < ' ') {
                        sb.append("\\u").append(String.format("%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append("\"")
        return sb.toString()
    }

    private fun sha256(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
    private val SHA256_HEX = Regex("^[a-f0-9]{64}$")
}
