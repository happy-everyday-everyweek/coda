package com.coda.mobileui.workspace

import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.LinuxEnv
import com.coda.mobileui.core.Workspaces
import java.io.File

/**
 * 容器内的 Git 调用层。
 *
 * 仓库路径先换算成容器内路径再传 -C，因此宿主路径与容器路径不一致时也能对上。
 * 所有方法都是同步的，调用方负责放到后台线程。
 */
object Git {
    private class RepositoryLock {
        var users = 0
    }

    private val repositoryLocks = mutableMapOf<File, RepositoryLock>()

    private fun File.canonicalOrAbsolute(): File = runCatching { canonicalFile }.getOrElse { absoluteFile.normalize() }

    /**
     * 交给后台线程的完整操作。锁不能只包住单条命令：例如 [mergeInto] 的 checkout 和
     * merge 之间不允许另一页切分支。读也要串行（status 会拿 index.lock）。
     * 路径解析和等待都在执行时才发生，绝不在主线程或持有全局表锁时跑 Git。
     */
    internal fun <T> serialized(
        root: File,
        work: () -> T,
    ): () -> T =
        {
            // linked worktree 各有 HEAD，但共享 refs 和 config；用公共目录而非工作树作键。
            // 未初始化时预用将要创建的 .git，确保 init 前后仍是同一把锁。
            val canonical = root.canonicalOrAbsolute()
            val key = GitWorkspace.commonDir(canonical)?.canonicalOrAbsolute() ?: File(canonical, ".git")
            val lock =
                synchronized(repositoryLocks) {
                    // 等待者也计数，避免持有者退出时删掉仍有线程在等的锁。
                    repositoryLocks.getOrPut(key, ::RepositoryLock).also { it.users++ }
                }
            try {
                synchronized(lock, work)
            } finally {
                synchronized(repositoryLocks) {
                    if (--lock.users == 0) repositoryLocks.remove(key)
                }
            }
        }

    /** 一次 Git 命令的结果。 */
    data class Result(
        val ok: Boolean,
        val output: String,
    ) {
        /** 惰性逐行处理，去掉行末的 \r 和空行，末尾才 toList（OCR low #523）。 */
        fun lines(): List<String> =
            output
                .lineSequence()
                .map { it.trimEnd('\r') }
                .filter { it.isNotEmpty() }
                .toList()
    }

    /** 一次 diff 读取的结果。text 为空表示没有改动，truncated 为真表示过长被截断。 */
    data class Diff(
        val text: String,
        val truncated: Boolean,
        /**
         * 读取失败（index.lock、属主 fatal、参数不合法等）。
         *
         * 此时 [text] 为空，但不代表「没有改动」——调用方据此把失败如实展示，而不是
         * 显示成干净工作区（OCR high）。默认 false，保持既有构造点兼容。
         */
        val failed: Boolean = false,
    )

    private val FIELD = "\u001f"
    private val RECORD = "\u001e"

    /**
     * 每次调用都显式放开安全目录，但**只放开当前工作区**。
     *
     * 容器里的进程身份是伪造的 root，而宿主 /sdcard 上的文件属主是应用自身。这种不一致会让
     * git 把工作区判成「属主可疑」：写操作（init、add、commit）照样成功，读操作
     * （rev-parse、status、log）一律 fatal。表现就是初始化完成了，界面却一直说没初始化。
     *
     * 不能用 `safe.directory=*`：那等于对所有仓库关掉属主校验。工作区里只要出现一个
     * 属主异常的 .git（克隆、解压、从远端拉来的都算），它的 hooks、core.fsmonitor、
     * core.pager、别名就会以 root 身份被执行，等于白送一条提权路径（#518）。
     */
    private fun safeDirectory(
        env: LinuxEnv,
        root: File,
    ): List<String> {
        val out = mutableListOf("-c", "safe.directory=" + env.guestPath(root.absolutePath))
        // git 校验的是仓库 **toplevel**（worktree 还要 commondir），不是 -C 目录（#782）。
        // 工作区是父仓库的子目录、或路径含符号链接（/sdcard → /storage/self/primary）时，
        // 只放开工作区路径仍会 dubious ownership，isRepo 返回 false，界面提示「不是仓库」
        // 并引导用户在已有仓库里 init。这里把探测到的真实路径一并放开。
        for (extra in discoveredRoots(env, root)) {
            out += listOf("-c", "safe.directory=$extra")
        }
        if (out.size > 2) {
            // 放开的是**父仓库/主仓库**的属主校验，后续 status/diff 会执行那个仓库
            // 自己的配置（OCR medium）：core.fsmonitor 是索引刷新时运行的外部命令，
            // core.hooksPath 指向仓库内的钩子目录，别名可以 `!sh` 起 shell。
            // 探测命令带的 hooksPath=/dev/null 只保护探测这一条，保护不了后续调用。
            // 这里对每条后续命令统一压制：hooksPath 置空目录，fsmonitor 关掉，
            // pager 关掉（pager 也可能被配置成任意命令）。alias 无法用 -c 逐个清除，
            // 但本模块只调用固定的内置子命令名，git 对内置命令不查 alias，风险可控。
            out +=
                listOf(
                    "-c",
                    "core.hooksPath=/dev/null",
                    "-c",
                    "core.fsmonitor=false",
                    "-c",
                    "core.pager=cat",
                    // diff.external 与 textconv 驱动也是外部命令执行向量：
                    // 本模块的 diff HEAD / diff --cached 都会走它们（OCR 复审 high）。
                    // 置空 diff.external；attributesFile 指向空文件让仓库自定义
                    // diff.<driver>.command/textconv 无从挂上；autocrlf 关掉，
                    // 但 clean/smudge filter 由 .gitattributes 内联定义，-c 清不掉，
                    // 这一条已知残余风险记录在案（父仓库属主异常本身已是前提）。
                    "-c",
                    "diff.external=",
                    "-c",
                    "core.attributesFile=/dev/null",
                    "-c",
                    "core.autocrlf=false",
                )
        }
        return out
    }

    /** 已探测到的 toplevel/commondir，按工作区路径缓存：每次 git 调用都探一遍太贵。 */
    private val discovered = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /**
     * 环境里 git 是否支持 --path-format（2.31+）。
     *
     * 能力属于某个具体的 git 二进制，缓存必须按环境区分（OCR medium）：进程级共享会让
     * 旧 env 学到的 false 波及新 env，反之也会让旧 env 跑不认识的选项。
     * 键里带上 rootfs 的路径与目录 mtime，重新装配（换 rootfs）后自然重新探测。
     */
    private val pathFormatSupported = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 能力缓存的键：rootfs 路径 + 目录 mtime（重新装配后 mtime 变化）。 */
    private fun rootfsKey(env: LinuxEnv): String = env.rootfs.absolutePath + "@" + env.rootfs.lastModified()

    /**
     * 探测真实仓库根。
     *
     * 探测本身也要过属主校验，所以先用 `safe.directory=*` **只跑这一条只读命令**
     * 拿到路径，之后的所有调用仍只放开具体路径。这里不接受任何写操作，
     * 也不执行 hooks/pager/fsmonitor（rev-parse 不触发它们）。
     */
    private fun discoveredRoots(
        env: LinuxEnv,
        root: File,
    ): List<String> {
        val key = root.absolutePath
        discovered[key]?.let { return it }
        val guest = env.guestPath(key)
        // 探测命令本身也可能因为 git 太老（--path-format 需要 2.31+）而失败，
        // 所以失败时**不缓存**（#782）：缓存空表会让后续所有调用永远拿不到
        // 真实 toplevel，即使用户随后 git init 了也不会重试。
        val base = listOf("git", "-c", "safe.directory=*", "-c", "core.hooksPath=/dev/null", "-C", guest, "rev-parse")
        // --path-format=absolute 需要 git 2.31+；老版本上先试带它的，
        // 失败再退回不带（输出可能是相对路径，下面按 guest 拼绝对）。
        // 能力判定按环境（rootfs）缓存：不缓存的话老 git 上非仓库工作区每次刷新都要
        // 白跑两条最长 15s 的失败探测（OCR medium）。
        val envKey = rootfsKey(env)
        var probe: LinuxEnv.ShellResult? = null
        if (pathFormatSupported[envKey] != false) {
            probe = env.exec(base + listOf("--path-format=absolute", "--show-toplevel", "--git-common-dir"), 15_000L)
            if (probe.ok) {
                pathFormatSupported[envKey] = true
            } else if (probe.output.contains("unknown option") || probe.output.contains("unknown non-dashed option")) {
                // 明确的「不认识这个选项」才判老 git；其他失败（不是仓库等）
                // 不能据此下结论，下次仍先试新写法。
                pathFormatSupported[envKey] = false
                probe = null
            }
        }
        if (probe == null) {
            probe = env.exec(base + listOf("--show-toplevel", "--git-common-dir"), 15_000L)
        }
        if (!probe.ok) {
            // 不是仓库、或 git 不可用：不缓存，下次调用还会重试。
            return emptyList()
        }
        // exec 把 stderr 并进 stdout：git/proot 在退出码 0 时也可能带
        // warning:/hint:/proot 诊断行。只排除 fatal 不够，诊断文本会被拼成
        // safe.directory=$guest/<诊断> 白名单进每条后续 argv（OCR 复审 high）。
        // 正向路径形状检查：绝对路径，或相对路径（`.`/`..`/`../…`）。
        // 路径允许含空格（Android 上 `/sdcard/My Files/…` 很常见），不能再用
        // 「不含空格」当筛子（OCR medium）；改为排除诊断行前缀 + 形状判断。
        val kept =
            probe.output
                .lines()
                .map { it.trim() }
                .filter { line ->
                    line.isNotEmpty() &&
                        !line.startsWith("fatal:", ignoreCase = true) &&
                        !line.startsWith("warning:", ignoreCase = true) &&
                        !line.startsWith("hint:", ignoreCase = true) &&
                        !line.startsWith("error:", ignoreCase = true) &&
                        !line.contains('\t') &&
                        // 不带 --path-format 的老 git 输出相对路径：`.`（commondir 即 .git 在 cwd）
                        // 与 `../…`（linked worktree）都合法。
                        (line.startsWith("/") || line.startsWith("../") || line == ".." || line == ".")
                }.map { if (it.startsWith("/")) it else "$guest/$it" }
                .distinct()
        // 不再按「与 guest 有前缀关系」过滤：那恰好会丢掉本次要修的两种情况——
        // 符号链接解析后的 toplevel（/sdcard → /storage/self/primary）与
        // linked worktree 的 commondir（指向主仓库，是工作区的兄弟目录）。
        // 这些路径都是 git 自己报出来的、与当前仓库确有关联，放开它们是安全的。
        // 空结果不缓存（OCR medium）：15s 超时或探测输出被过滤时拿到的空表若被缓存，
        // 之后这个工作区的每次调用都拿不到额外 safe.directory，读操作会一直失败到进程重启。
        if (kept.isNotEmpty()) discovered[key] = kept
        return kept
    }

    /** 网络操作超时：移动网络下推送/拉取大仓库远超默认的 60 秒。 */
    private const val NETWORK_TIMEOUT_MS = 300_000L

    /** 克隆超时：大仓库整仓下载，再放宽一档。 */
    private const val CLONE_TIMEOUT_MS = 600_000L

    /** 一个提交。 */
    data class Commit(
        val hash: String,
        val parents: List<String>,
        val author: String,
        val time: Long,
        val refs: String,
        val subject: String,
    )

    /** URL 里的 userinfo（含 token/密码）；日志脱敏用，见 [redactCredentials]。 */
    private val URL_USERINFO = Regex("""([a-zA-Z][a-zA-Z0-9+.\-]*://)[^/\s@]+@""")

    /**
     * 日志脱敏（OCR medium）：`remote get-url`、`remote set-url`、`clone` 的输出里
     * 常带 URL 凭据（`https://user:ghp_xxx@host/repo.git`），直接落日志会长期留在
     * 应用日志里。只用于日志，不改返回值。
     */
    private fun redactCredentials(text: String): String = URL_USERINFO.replace(text) { "${it.groupValues[1]}***@" }

    private fun run(
        env: LinuxEnv,
        root: File,
        args: List<String>,
        timeoutMs: Long = 60_000L,
    ): Result {
        val result =
            env.exec(
                listOf("git") + safeDirectory(env, root) + listOf("-C", env.guestPath(root.absolutePath)) + args,
                timeoutMs = timeoutMs,
            )
        // 每次调用都落日志：git 的失败原因（认证、网络、冲突）只存在于输出里，
        // 不记下来，用户关掉结果卡片后就无从排查。
        val head = args.firstOrNull() ?: "?"
        if (result.ok) {
            AppLog.d("Git", "$head 完成：${redactCredentials(result.output).take(200)}")
        } else {
            AppLog.w("Git", "$head 失败（码 ${result.code}）：${redactCredentials(result.output).take(400)}")
        }
        return Result(result.ok, result.output.trimEnd())
    }

    /**
     * 失败时不要拿输出当数据。
     *
     * exec 把 stderr 并进了 stdout，`status`、`branch`、`diff` 失败时输出里是
     * `fatal: ...` 之类的错误文本；直接按行解析会把它当分支名或变更文件渲染出来。
     */
    private fun Result.data(): String = if (ok) output else ""

    /** 目录是否是 Git 仓库。 */
    fun isRepo(
        env: LinuxEnv,
        root: File,
    ): Boolean = probe(env, root).first

    /**
     * 探测目录是否在仓库内，并带回原始输出。
     *
     * 判据不是「整段输出等于 true」：命令输出里可能混入容器或 git 自己的提示行，只有精确比对
     * 会让判定永久为假。这里逐行找 true，同时要求命令本身成功。第二个返回值在不成立时给出
     * 原始输出，界面可以直接把它显示出来，不必再靠猜。
     */
    fun probe(
        env: LinuxEnv,
        root: File,
    ): Pair<Boolean, String> {
        val result = run(env, root, listOf("rev-parse", "--is-inside-work-tree"))
        val inside = result.output.lineSequence().any { it.trim() == "true" }
        return (result.ok && inside) to result.output.trim()
    }

    /** 初始化仓库。 */
    fun init(
        env: LinuxEnv,
        root: File,
    ): Result =
        run(env, root, listOf("init", "-b", "main"))
            .let { if (it.ok) it else run(env, root, listOf("init")) }
            .also {
                // 新建仓库后必须重探 toplevel：之前「不是仓库」的探测结果不能继续用。
                discovered.remove(root.absolutePath)
            }

    /** 当前分支名；游离头指针时给出短哈希。 */
    fun branch(
        env: LinuxEnv,
        root: File,
    ): String {
        branchOrNull(env, root)?.let { return it }
        return run(env, root, listOf("rev-parse", "--short", "HEAD")).data().trim()
    }

    /**
     * 具名分支名；detached HEAD 时返回 null。
     *
     * [branch] 在 detached 时退回短 hash，展示没问题，但推送决策不能拿
     * 字符串形状去猜「这是不是 hash」——`deadbeef` 也是合法分支名。
     * symbolic-ref 的成败就是事实本身，直接把它交给调用方。
     */
    fun branchOrNull(
        env: LinuxEnv,
        root: File,
    ): String? = run(env, root, listOf("symbolic-ref", "--short", "-q", "HEAD")).data().trim().ifEmpty { null }

    /**
     * 工作区所在仓库的根目录。
     *
     * 工作区可能只是某个仓库的子目录：此时 `add -A` 的默认范围是整棵树，
     * 界面必须知道这件事，写操作也要按工作区目录收窄。
     */
    fun repoRoot(
        env: LinuxEnv,
        root: File,
    ): String = run(env, root, listOf("rev-parse", "--show-toplevel")).data().trim()

    /**
     * 变更列表，读失败返回 null（OCR #825）：把失败折叠成空列表会让
     * index.lock/属主 fatal 被界面当成「工作区干净」，误导用户丢弃工作。
     * 快照路径用这个变体，把「读取失败」如实显示出来。
     */
    fun changesOrNull(
        env: LinuxEnv,
        root: File,
    ): List<String>? {
        val r = run(env, root, listOf("status", "--porcelain", "--", "."))
        return if (r.ok) r.output.lines().filter { it.isNotBlank() } else null
    }

    /** 提交图：跨全部分支按拓扑序取最近若干条。 */
    fun graph(
        env: LinuxEnv,
        root: File,
        limit: Int = 300,
    ): List<Commit> = graphOrNull(env, root, limit).orEmpty()

    internal fun graphOrNull(
        env: LinuxEnv,
        root: File,
        limit: Int,
    ): List<Commit>? {
        val format = "%H$FIELD%P$FIELD%an$FIELD%at$FIELD%d$FIELD%s$RECORD"
        val result = run(env, root, listOf("log", "--all", "--topo-order", "--pretty=format:$format", "-n", limit.toString()))
        if (!result.ok) return null
        if (result.output.isEmpty()) return emptyList()
        return result.output.split(RECORD).mapNotNull { record ->
            val text = record.trim('\n', '\r', ' ')
            if (text.isEmpty()) return@mapNotNull null
            val parts = text.split(FIELD)
            if (parts.size < 6) return@mapNotNull null
            val hash = parts[0].trim()
            if (hash.isEmpty()) return@mapNotNull null
            Commit(
                hash = hash,
                parents = parts[1].trim().split(' ').filter { it.isNotEmpty() },
                author = parts[2],
                time = parts[3].toLongOrNull() ?: 0L,
                refs = parts[4].trim().trimStart('(').trimEnd(')'),
                subject = parts[5].trim(),
            )
        }
    }

    /** 两类分支都要区分「没有分支」和「无法读取」。 */
    internal fun branchesOrNull(
        env: LinuxEnv,
        root: File,
        remote: Boolean,
    ): List<String>? {
        val args = if (remote) listOf("branch", "-r") else listOf("branch")
        val result = run(env, root, args + "--format=%(refname:short)")
        return if (result.ok) result.lines() else null
    }

    /**
     * 已配置的远端名（#96）。
     *
     * 拉取/推送入口的可见性必须按这个判断，而不是 `branch -r`：
     * 刚 `remote add`、还没 fetch 过的仓库 branch -r 是空的，
     * 按它判断会让入口根本不出现，用户无法完成第一次推送。
     */
    fun remotes(
        env: LinuxEnv,
        root: File,
    ): List<String> = remotesOrNull(env, root) ?: emptyList()

    /** 远端名列表，读失败返回 null（OCR #825）：失败折叠成空会让拉取/推送从菜单消失。 */
    fun remotesOrNull(
        env: LinuxEnv,
        root: File,
    ): List<String>? {
        val r = run(env, root, listOf("remote"))
        return if (r.ok) r.output.lines().filter { it.isNotBlank() } else null
    }

    /** 某个远端的 fetch URL；不存在时返回空串。 */
    fun remoteUrl(
        env: LinuxEnv,
        root: File,
        name: String,
    ): String {
        if (!isSafeRef(name)) return ""
        return run(env, root, listOf("remote", "get-url", name)).let { if (it.ok) it.output.trim() else "" }
    }

    /** 添加或改写远端 URL。已存在同名远端时走 set-url，避免 "remote already exists"。 */
    fun setRemote(
        env: LinuxEnv,
        root: File,
        name: String,
        url: String,
    ): Result {
        if (!isSafeRef(name)) return Result(false, "远端名不合法：$name")
        // 与 clone 同一套校验（OCR #825）：手写的换行检查比 isSafeUrl 弱，
        // 漏其他控制字符与空格；ext::/fd:: 传输会在 pull/push 时执行外部命令。
        if (!isSafeUrl(url)) return Result(false, "远端地址不合法：$url")
        val exists = remotes(env, root).contains(name)
        return if (exists) {
            run(env, root, listOf("remote", "set-url", name, url))
        } else {
            run(env, root, listOf("remote", "add", name, url))
        }
    }

    /** 单个提交的完整信息。 */
    fun show(
        env: LinuxEnv,
        root: File,
        hash: String,
    ): Result = run(env, root, listOf("show", "--stat", "--date=format:%Y-%m-%d %H:%M", "--pretty=format:%h %ad%n%an%n%n%s%n%n%b", hash))

    /** 普通提交仅限当前工作区。合并必须由冲突处理页显式完成。 */
    fun commitAll(
        env: LinuxEnv,
        root: File,
        message: String,
    ): Result {
        // 空消息直接挡掉：git 会以非 0 退出，用户看到的只是一段用法说明，
        // 容易误以为仓库坏了。
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return Result(false, "提交信息不能为空")
        // 必须在 add 之前检查整个索引，否则 add 会把尚带冲突标记的文件直接标为已解决。
        val merge = mergeStateOrNull(env, root) ?: return Result(false, "无法读取合并状态，已取消提交")
        if (merge.pending) return Result(false, "请先处理未合并的文件，或完成、中止当前合并")
        val staged = addAllWithRepair(env, root)
        if (!staged.ok) return staged
        val pending = changesOrNull(env, root) ?: return Result(false, "无法读取待提交变更")
        if (pending.isEmpty()) return Result(false, "没有可提交的变更")
        // 仅限定 add 不够：普通 commit 会吞掉父仓库中已经暂存的其它路径。
        // 交由 Git 做部分提交，既不重置索引，也不丢失外部路径的部分暂存内容。
        return run(env, root, listOf("commit", "--only", "-m", trimmed, "--", "."))
    }

    fun checkout(
        env: LinuxEnv,
        root: File,
        name: String,
    ): Result {
        if (!isSafeRef(name)) return Result(false, "分支名不合法：$name")
        return run(env, root, listOf("checkout", name))
    }

    /**
     * 分支/引用名是否安全。
     *
     * 以 `-` 开头的名字会被 git 当成选项（例如 `--orphan`），能改配置甚至执行外部命令；
     * 空白、控制字符与 `..` 也会让参数越过单值语义。这里在不误伤正常分支名的前提下挡掉它们。
     */
    internal fun isSafeRef(value: String): Boolean {
        if (value.isEmpty() || value.startsWith("-")) return false
        if (value.contains("..") || value.contains("//")) return false
        return value.none { it.code < 0x20 || it in FORBIDDEN_REF_CHARS }
    }

    /**
     * 引用名里不允许出现的字符（OCR low #831）。
     *
     * 原来在 [isSafeRef] 里每次调用现构一个 `setOf`，而这个函数对每个分支名、
     * 远端名、起点名都要跑，`checkoutTracking` 一次就调两遍。提到对象级只分配一次。
     */
    private val FORBIDDEN_REF_CHARS = charArrayOf('~', '^', ':', '?', '*', '[', '\\', ' ')

    /**
     * 远端地址是否安全：挡选项写法、控制字符，以及危险传输（OCR #825）。
     * `ext::sh -c …` 会在 pull/push 时以伪造 root 身份执行外部命令，
     * `fd::` 同理可接任意文件描述符；两者一律拒绝。
     */
    internal fun isSafeUrl(value: String): Boolean =
        value.isNotBlank() &&
            !value.startsWith("-") &&
            !value.startsWith("ext::") &&
            !value.startsWith("fd::") &&
            value.none { it.code < 0x20 || it == ' ' }

    /**
     * 检出远端分支：在本地建同名（去掉 remote 前缀）分支并跟踪它。
     *
     * 直接 `git checkout origin/x` 会进游离 HEAD，用户在分支页点「检出」就得到一个
     * 不能提交的状态。这里显式 -b，语义与命令行一致。
     */
    fun checkoutTracking(
        env: LinuxEnv,
        root: File,
        remoteBranch: String,
    ): Result {
        val local = remoteBranch.substringAfter('/')
        if (local.isEmpty()) return Result(false, "分支名不合法：$remoteBranch")
        if (!isSafeRef(local) || !isSafeRef(remoteBranch)) {
            return Result(false, "分支名不合法：$remoteBranch")
        }
        val created = run(env, root, listOf("checkout", "-b", local, "--track", remoteBranch))
        if (created.ok) return created
        // 本地同名分支已存在（重复检出已 fetch 的远端分支是常态，OCR #825）：
        // 对齐 git DWIM——切到既有分支并把上游指到该远端分支。
        if (branchesOrNull(env, root, remote = false)?.contains(local) == true) {
            val switched = run(env, root, listOf("checkout", local))
            if (!switched.ok) return switched
            run(env, root, listOf("branch", "--set-upstream-to", remoteBranch, local))
            return switched
        }
        return created
    }

    /** 当前 HEAD 的完整 hash；没有提交或不在仓库里时返回空串。 */
    fun headHash(
        env: LinuxEnv,
        root: File,
    ): String {
        val result = run(env, root, listOf("rev-parse", "HEAD"))
        return if (result.ok) {
            result.output
                .trim()
                .lineSequence()
                .firstOrNull()
                .orEmpty()
        } else {
            ""
        }
    }

    /**
     * 创建分支。[checkout] 决定是否同时切过去（#88）。
     *
     * 之前无论哪个入口都是 `checkout -b`，UI 却只说「新建分支」，
     * 用户以为只是建了个引用，实际 HEAD 已经切走、后续提交落到新分支。
     * 现在两种语义分开，由调用方明确选择。
     */
    fun createBranch(
        env: LinuxEnv,
        root: File,
        name: String,
        startPoint: String?,
        checkout: Boolean = true,
    ): Result {
        if (!isSafeRef(name)) return Result(false, "分支名不合法：$name")
        if (!startPoint.isNullOrEmpty() && !isSafeRef(startPoint)) {
            return Result(false, "起点不合法：$startPoint")
        }
        val verb = if (checkout) listOf("checkout", "-b") else listOf("branch")
        return if (startPoint.isNullOrEmpty()) {
            run(env, root, verb + name)
        } else {
            run(env, root, verb + listOf(name, startPoint))
        }
    }

    fun deleteBranch(
        env: LinuxEnv,
        root: File,
        name: String,
        force: Boolean,
    ): Result {
        if (!isSafeRef(name)) return Result(false, "分支名不合法：$name")
        return run(env, root, listOf("branch", if (force) "-D" else "-d", name))
    }

    fun merge(
        env: LinuxEnv,
        root: File,
        name: String,
        noFastForward: Boolean,
    ): Result {
        if (!isSafeRef(name)) return Result(false, "分支名不合法：$name")
        return run(env, root, if (noFastForward) listOf("merge", "--no-ff", name) else listOf("merge", name))
    }

    internal fun mergeAbort(
        env: LinuxEnv,
        root: File,
        expectedMerge: MergeState? = null,
    ): Result {
        validateExpectedMerge(env, root, expectedMerge)?.let { return it }
        return run(env, root, listOf("merge", "--abort"))
    }

    fun pull(
        env: LinuxEnv,
        root: File,
    ): Result = run(env, root, listOf("pull", "--ff-only"), timeoutMs = NETWORK_TIMEOUT_MS)

    /**
     * 推送。
     *
     * 新仓库（init + remote add）第一次推送没有上游，裸 `push` 必然失败。
     * 命中这种错误时补一次 `--set-upstream`，用当前分支名与唯一的远端。
     */
    fun push(
        env: LinuxEnv,
        root: File,
    ): Result {
        val first = run(env, root, listOf("push"), timeoutMs = NETWORK_TIMEOUT_MS)
        if (first.ok || !first.output.contains("no upstream branch")) return first
        // 只有恰好一个远端时才自动设上游（#783）：多远端下取第一个会把提交
        // 推到恰好排在前面的那个远端，属于不可逆的数据外泄。
        val decision =
            GitPushPolicy.decide(
                firstError = first.output,
                remotes = run(env, root, listOf("remote")).data().lines(),
                branch = branchOrNull(env, root),
            )
        val remote = decision.remote ?: return Result(false, first.output + "\n" + decision.reason)
        return run(
            env,
            root,
            listOf("push", "--set-upstream", remote, decision.branch),
            timeoutMs = NETWORK_TIMEOUT_MS,
        )
    }

    /** 克隆远程仓库到指定目录。网络操作，超时放宽到 10 分钟。 */
    fun clone(
        env: LinuxEnv,
        url: String,
        targetDir: File,
    ): Result {
        // 以 `-` 开头的地址会被 git 当成选项（--upload-pack 之类可执行外部命令）。
        if (!isSafeUrl(url)) return Result(false, "仓库地址不合法：$url")
        return run(
            env,
            targetDir.parentFile ?: targetDir,
            listOf("clone", url, targetDir.name),
            timeoutMs = CLONE_TIMEOUT_MS,
        )
    }

    /** 组装展示用的状态摘要。 */
    fun summarize(
        env: LinuxEnv,
        root: File,
    ): String {
        val changes = changesOrNull(env, root) ?: return "变更读取失败"
        return if (changes.isEmpty()) "无未提交变更" else "${changes.size} 个未提交变更"
    }

    /** 把最近一次提交渲染成单行文本。 */
    fun describe(commit: Commit): String {
        val short = commit.hash.take(7)
        return if (commit.refs.isEmpty()) "$short ${commit.subject}" else "$short ${commit.refs} ${commit.subject}"
    }

    /**
     * 未提交改动的完整 diff（已暂存 + 未暂存）。
     *
     * 优先 `git diff HEAD` 一次拿到全部；仓库还没有任何提交时 HEAD 不存在，这条命令
     * 会失败，退回到分别取未暂存与已暂存两段再拼起来。未跟踪文件不在 diff 里，
     * 界面另有提示。读取失败时置 [Diff.failed]，不能把 fatal 文本当 diff 内容，
     * 也不能折叠成「没有改动」（OCR high）。
     */
    fun diffUncommitted(
        env: LinuxEnv,
        root: File,
        limit: Int = 160_000,
    ): Diff {
        // 每段都与 status、add、commit 使用同一个目录范围，且不运行外部 diff 驱动。
        fun diff(vararg args: String) =
            run(env, root, listOf("diff", "--no-ext-diff", "--no-textconv") + args + listOf("--", "."), timeoutMs = 120_000L)

        val head = diff("HEAD")
        var text = head.data()
        var failed = false
        if (!head.ok) {
            val revision = run(env, root, listOf("rev-parse", "--revs-only", "HEAD"))
            if (!revision.ok || revision.output.isNotEmpty()) return Diff("", false, true)
            val unstaged = diff()
            val staged = diff("--cached")
            // exec 把 stderr 并进 stdout：失败输出不能当 diff 内容，用 data() 过滤。
            text = listOf(unstaged.data(), staged.data()).filter { it.isNotBlank() }.joinToString("\n")
            // HEAD 不存在时 head 失败属于正常；但分段命令自己也失败（index.lock、
            // 属主 fatal）就说明读不到，如实标记而不是当成干净工作区。
            failed = !unstaged.ok || !staged.ok
        }
        return if (text.length > limit) Diff(text.take(limit), true, failed) else Diff(text, false, failed)
    }

    /**
     * 把 [source] 合并进 [target]。
     *
     * 先切到 target 再 merge source——这是 git 的语义：merge 只能往当前分支上合。
     * 切换失败（例如本地有未提交改动挡着）就直接返回那一步的输出，不去动工作区。
     */
    fun mergeInto(
        env: LinuxEnv,
        root: File,
        target: String,
        source: String,
    ): Result {
        val checkout = checkout(env, root, target)
        if (!checkout.ok) return checkout
        return merge(env, root, source, false)
    }

    /** 合并中可能已没有 U 项；反过来，变基或 stash 冲突可能没有 MERGE_HEAD。 */
    internal data class MergeIdentity(
        /** 被合并进来的提交（MERGE_HEAD）；非 merge 冲突时为空。 */
        val source: String?,
        /** 合并目标的分支；游离 HEAD 时为空，但 targetHead 仍能识别目标。 */
        val target: String?,
        /** 合并开始时目标分支的 HEAD。 */
        val targetHead: String?,
        /** Git 写入 ORIG_HEAD 的合并开始快照。 */
        val startHead: String?,
    )

    internal data class MergeState(
        val head: String? = null,
        val files: List<String> = emptyList(),
        val target: String? = null,
        val targetHead: String? = null,
        val startHead: String? = null,
    ) {
        val pending: Boolean get() = head != null || files.isNotEmpty()
        val canFinish: Boolean get() = head != null && files.isEmpty()
        val localFiles: List<String> get() = files.filterNot { it.startsWith("../") }
        val identity: MergeIdentity get() = MergeIdentity(head, target, targetHead, startHead)

        fun sameMergeIdentity(other: MergeState): Boolean = identity == other.identity
    }

    internal fun mergeStateOrNull(
        env: LinuxEnv,
        root: File,
    ): MergeState? {
        val files = conflictsOrNull(env, root) ?: return null
        // 读出目标分支和目标 HEAD，不能只靠 MERGE_HEAD 认领一次合并：同一来源提交
        // 可以在另一个分支、或目标 HEAD 已变化后重新发起。所有写操作都用这组身份在
        // 仓库锁内复核，旧页面因此不会碰到新合并的索引或工作区。
        // 未诞生分支允许首次普通提交，但不能完成合并。精确查找 HEAD 引用，
        // 避免 rev-parse HEAD 在没有目标提交时返回同名文件或标签。
        val targetHeadResult = run(env, root, listOf("show-ref", "--verify", "--hash", "HEAD"))
        val targetHead = targetHeadResult.data().trim().ifEmpty { null }
        val target = branchOrNull(env, root)
        // 同时取对象和完整引用名；只有工作树的 MERGE_HEAD 才是合并，不能把同名 tag 或分支
        // 当作完成合并的许可。关闭歧义提示时 Git 优先解析工作树引用，避免警告混入数据。
        val args =
            listOf(
                "-c",
                "core.warnAmbiguousRefs=false",
                "rev-parse",
                "--revs-only",
                "MERGE_HEAD",
                "--symbolic-full-name",
                "MERGE_HEAD",
            )
        val head = run(env, root, args)
        if (!head.ok) return null
        if (head.output.isEmpty()) return MergeState(files = files, target = target, targetHead = targetHead)
        val (hash, name) = head.lines().takeIf { it.size == 2 } ?: return null
        return when {
            name == "MERGE_HEAD" -> {
                if (targetHead == null) return null
                // ORIG_HEAD 是 Git 保存的合并开始快照；正常 merge 时它等于目标 HEAD，额外带上它
                // 能挡住手工改写 HEAD/合并元数据后仍恰好重用来源提交的旧操作。
                val orig = run(env, root, listOf("rev-parse", "--verify", "ORIG_HEAD"))
                val startHead = orig.data().trim().ifEmpty { null }
                MergeState(hash, files, target, targetHead, startHead)
            }
            name.startsWith("refs/") -> MergeState(files = files, target = target, targetHead = targetHead)
            else -> null
        }
    }

    /** 在调用方已持有仓库写锁时核对页面捕获的合并身份。 */
    private fun validateExpectedMerge(
        env: LinuxEnv,
        root: File,
        expectedMerge: MergeState?,
    ): Result? {
        if (expectedMerge == null) return null
        val current = mergeStateOrNull(env, root) ?: return Result(false, "读取合并状态失败")
        if (!current.sameMergeIdentity(expectedMerge)) return Result(false, "合并已变化，请刷新后重试")
        return null
    }

    /** 冲突列表，读失败返回 null（OCR #825）：失败折叠成空会误报「没有冲突文件」。 */
    fun conflictsOrNull(
        env: LinuxEnv,
        root: File,
    ): List<String>? {
        // :/ 检查整个索引；ls-files 路径相对 -C，目录外的冲突可见但不可在此操作。
        // 一个文件有多个 stage；只在首个制表符处分割，-z 保留空格、中文和换行。
        val r = run(env, root, listOf("ls-files", "--unmerged", "-z", "--", ":/"))
        if (!r.ok) return null
        if (r.output.isEmpty()) return emptyList()
        if (!r.output.endsWith('\u0000')) return null
        val files = linkedSetOf<String>()
        for (record in r.output.dropLast(1).split('\u0000')) {
            val file = record.substringAfter('\t', "")
            if (file.isEmpty()) return null
            files += file
        }
        return files.toList()
    }

    /** 全部标记为已解决（不改变内容，只进暂存区）。 */
    fun addAll(
        env: LinuxEnv,
        root: File,
    ): Result = addAllWithRepair(env, root)

    /**
     * `git add -A`，失败时先修一次对象目录再重试。
     *
     * 工作区在容器里被移动或复制过之后，`.git/objects` 的分片目录可能没跟着建出来，
     * 于是 `git add` 直接报 "unable to write file .git/objects/xx/…: No such file or directory"
     * 并以 "fatal: adding files failed" 结束。这种状态修起来很轻：把分片目录补上就行。
     */
    private fun addAllWithRepair(
        env: LinuxEnv,
        root: File,
    ): Result {
        // OCR low #519：先直接 add；健康仓库不再每次多建 256 个分片目录、重写 info/exclude。
        // 只有命中对象库缺失类错误时才修复并重试（下面 broken 分支）。
        // 显式限定为当前工作区目录：工作区只是父仓库的子目录时，裸 `add -A`
        // 会把整棵树（含工作区之外）的改动一起暂存，界面显示的变更数却只有子目录。
        val first = run(env, root, listOf("add", "-A", "--", "."))
        if (first.ok) return first
        val broken =
            first.output.contains("unable to write file") ||
                first.output.contains("failed to insert into database") ||
                first.output.contains("unable to index file")
        if (!broken) return first
        repairObjectDirs(root)
        return run(env, root, listOf("add", "-A", "--", "."))
    }

    /**
     * 补齐 `.git/objects` 的对象分片目录，并把 `.coda/` 排除出索引。
     *
     * 后者是应用自己写在每个工作区里的状态目录，不该出现在用户的提交里；
     * 之前没排除时，`.coda/workspace.json` 会被一起 add，索引写失败就把整次提交带崩。
     */
    private fun repairObjectDirs(root: File) {
        val gitDir = resolveGitDir(root) ?: return
        // worktree / 子模块的 gitdir 里没有对象库，真正的 objects 在 commondir 指向的
        // 公共目录（通常是父仓库的 .git）。不读 commondir 就会把分片建到无效路径，
        // 修复看起来成功、实际没修到，info/exclude 也写错地方（#520）。
        val commonDir = resolveCommonDir(gitDir)
        val objects = File(commonDir, "objects")
        File(objects, "info").mkdirs()
        File(objects, "pack").mkdirs()
        for (i in 0..255) {
            File(objects, String.format("%02x", i)).mkdirs()
        }
        runCatching {
            // exclude 属于公共目录：写在 worktree 私有目录里不会生效。
            val exclude = File(commonDir, "info/exclude")
            exclude.parentFile?.mkdirs()
            val text = if (exclude.isFile) exclude.readText() else ""
            if (text.lineSequence().none { it.trim() == ".coda/" }) {
                val sep = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
                exclude.writeText(text + sep + ".coda/\n")
            }
        }
    }

    /**
     * gitdir 下的 commondir 指向公共目录；没有该文件就是普通仓库，公共目录即自身。
     *
     * 相对路径按 gitdir 解析（git 的约定），并同样限定在合理范围内，
     * 避免仓库内容指定任意目录后我们往那里写文件。
     */
    private fun resolveCommonDir(gitDir: File): File {
        val marker = File(gitDir, "commondir")
        if (!marker.isFile) return gitDir
        val raw = runCatching { marker.readText().trim() }.getOrNull()
        if (raw.isNullOrEmpty()) return gitDir
        val candidate = if (File(raw).isAbsolute) File(raw) else File(gitDir, raw)
        val target = runCatching { candidate.canonicalFile }.getOrNull() ?: return gitDir
        val base = runCatching { gitDir.canonicalFile }.getOrElse { gitDir.absoluteFile }
        // 公共目录只认 gitdir 自身或其后代（OCR #825）：旧谓词接受任意祖先，
        // 仓库给的 commondir=../../../.. 会解析到 /sdcard/Download 之类的
        // 公共位置，256 个分片目录与 info/exclude 全建到任何 .git 之外。
        // linked worktree 的合法 commondir 是主仓库 .git，它恰好是 gitdir 的上两级
        // （gitdir = <main>/.git/worktrees/<name>，<main>/.git 即 commondir）。
        // 原来比较「父树的父级」永远对不上，会把修复写进 worktree 私有 gitdir
        // （那里没有对象库），静默回退 #520（OCR medium）。
        val acceptable =
            target == base ||
                target.path.startsWith(base.path + File.separator) ||
                (
                    target.name == ".git" &&
                        target == base.parentFile?.parentFile
                )
        return if (acceptable) target else gitDir
    }

    /** 解析真实的 .git 目录：普通仓库是目录，worktree/子模块是带 gitdir 的文件。 */
    private fun resolveGitDir(root: File): File? {
        val dot = File(root, ".git")
        if (dot.isDirectory) return dot
        if (dot.isFile) {
            val line =
                runCatching {
                    dot.readText().lineSequence().firstOrNull { it.startsWith("gitdir:") }
                }.getOrNull()
            val path = line?.removePrefix("gitdir:")?.trim()
            if (!path.isNullOrEmpty()) {
                val raw = if (File(path).isAbsolute) File(path) else File(root, path)
                val base = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
                val target = runCatching { raw.canonicalFile }.getOrElse { return null }
                // `.git` 文件的内容来自仓库本身，而仓库内容可能由 Agent 或远程代码写进来：
                // 不限定范围就相当于让仓库指定任意目录当 gitdir，随后修对象目录时会写到那里。
                // 只认工作区树内的目标（OCR #825）：path.contains("/.git/")
                // 会放行 /sdcard/Download/evil/.git/x 这类任意位置。
                // worktree 的 gitdir 在主仓库 .git/worktrees/<name> 下，
                // 允许主仓库与工作区互为兄弟（同一父树）覆盖该布局。
                val inside =
                    target == base ||
                        target.path.startsWith(base.path + File.separator) ||
                        // 嵌套在主仓库里的 worktree/子模块
                        (
                            (
                                target.name == ".git" || target.parentFile?.name == ".git" ||
                                    target.parentFile?.parentFile?.name == ".git"
                            ) &&
                                target.parentFile?.parentFile?.parentFile == base.parentFile
                        ) ||
                        // linked worktree：gitdir 形如 <main>/.git/worktrees/<name>。
                        // 原来比较的是 worktrees 目录的父级与 base 的父级，永远对不上，
                        // 主仓库与工作区为兄弟目录时修复路径不可达（OCR medium）。
                        // 这里改为比较主仓库目录与工作区目录（二者同父）。
                        (
                            target.parentFile?.name == "worktrees" &&
                                target.parentFile?.parentFile?.name == ".git" &&
                                target.parentFile
                                    ?.parentFile
                                    ?.parentFile
                                    ?.parentFile == base.parentFile
                        )
                if (!inside) return null
                return target
            }
        }
        return null
    }

    /** 只把一个文件标记为已解决。 */
    internal fun addFile(
        env: LinuxEnv,
        root: File,
        file: String,
        expectedMerge: MergeState? = null,
    ): Result {
        validateExpectedMerge(env, root, expectedMerge)?.let { return it }
        return run(env, root, listOf("--literal-pathspecs", "add", "--", file))
    }

    /**
     * 批量标记已解决（OCR #825）：逐文件 add 每个都起一次 proot+git，
     * 几十个冲突的合并要跑几分钟。git 接受多 pathspec，按 64 个一批。
     */
    internal fun addFiles(
        env: LinuxEnv,
        root: File,
        files: List<String>,
        expectedMerge: MergeState? = null,
    ): Result {
        validateExpectedMerge(env, root, expectedMerge)?.let { return it }
        if (files.isEmpty()) return Result(true, "")
        var last = Result(true, "")
        for (chunk in files.chunked(64)) {
            last = run(env, root, listOf("--literal-pathspecs", "add", "--") + chunk)
            if (!last.ok) return last
        }
        return last
    }

    /** 完成合并提交：用 merge 已经写好的信息，不再追问用户。 */
    internal fun commitMerge(
        env: LinuxEnv,
        root: File,
        expectedHead: String? = null,
        expectedMerge: MergeState? = null,
    ): Result {
        // 详情可能已过期（例如在另一个标签中中止了合并），不能误做一次普通提交。
        val merge = mergeStateOrNull(env, root) ?: return Result(false, "读取合并状态失败")
        if (expectedMerge != null && !merge.sameMergeIdentity(expectedMerge)) {
            return Result(false, "合并已变化，请刷新后重试")
        }
        if (!merge.canFinish) return Result(false, "合并已结束或仍有未解决的冲突")
        if (expectedHead != null && merge.head != expectedHead) return Result(false, "合并已变化，请刷新后重试")
        return run(env, root, listOf("commit", "--no-edit"))
    }

    /**
     * 冲突时整段取一边：ours 是当前分支（合并的目标），theirs 是被合并的分支。
     * 取完顺手 git add，让它从冲突列表里消失。
     */
    internal fun takeSide(
        env: LinuxEnv,
        root: File,
        file: String,
        ours: Boolean,
        expectedMerge: MergeState? = null,
    ): Result {
        validateExpectedMerge(env, root, expectedMerge)?.let { return it }
        val side = if (ours) "--ours" else "--theirs"
        val checkout = run(env, root, listOf("--literal-pathspecs", "checkout", side, "--", file))
        if (!checkout.ok) return checkout
        return addFile(env, root, file, expectedMerge)
    }

    /** 读冲突文件的内容，用于在页面上直接看冲突段。 */
    fun conflictSnippetOrNull(
        root: File,
        file: String,
        limit: Int = 60_000,
    ): String? {
        val base = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        val target = runCatching { File(root, file).canonicalFile }.getOrNull() ?: return null
        // 冲突文件名同样来自仓库内容；放开 `..` 就能把它变成「读任意文件」。
        if (target != base && !target.path.startsWith(base.path + File.separator)) {
            return null
        }
        if (!target.isFile) return null
        val text = runCatching { target.readText() }.getOrNull() ?: return null
        return if (text.length > limit) text.take(limit) + "\n\n（内容过长，已截断）" else text
    }

    /** 两个提交之间的差异，用于在画布上比较任意两点。 */
    fun diffRange(
        env: LinuxEnv,
        root: File,
        from: String,
        to: String,
        limit: Int = 160_000,
    ): Diff {
        // from/to 直接拼进同一个 argv 元素。以 `-` 开头会被 git 当成选项
        // （例如 `--output=/sdcard/x..HEAD` 可让 git 以伪造 root 写任意文件），
        // 与其他 rev/分支参数一样必须先过 isSafeRef（OCR high）。
        if (!isSafeRef(from) || !isSafeRef(to)) return Diff("", false, true)
        val result = run(env, root, listOf("diff", "--no-ext-diff", "--no-textconv", "$from..$to", "--"), timeoutMs = 120_000L)
        // 失败输出是 fatal 文本，不能当 diff 内容（OCR high）。
        val text = result.data()
        return if (text.length > limit) Diff(text.take(limit), true) else Diff(text, false, !result.ok)
    }

    /** 状态目录是否被忽略，用于提示用户把元数据目录排除在版本控制外。 */
    fun ignoresState(
        env: LinuxEnv,
        root: File,
    ): Boolean {
        val result = run(env, root, listOf("check-ignore", Workspaces.STATE_DIR))
        return result.ok && result.output.isNotEmpty()
    }
}
