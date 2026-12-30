package com.coda.mobileui.workspace

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.SettingRow
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.kyant.backdrop.backdrops.LayerBackdrop
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Git 页：自由画布的提交图 + 底部控制卡（#1136 起全部 Compose）。
 *
 * Git 是工作区的一个标签页，它的下一级内容（分支、提交、改动、diff）都在这**同一页**里
 * 换内容（[GitDetailState]），不新开标签、也不另开界面；顶栏给返回，底栏还是工作区那条。
 *
 * 列表一律交给设置页那套 MD3 组件渲染（[GitDetailState] 内部走 [com.coda.mobileui.ui.SettingsList]），
 * 本页只负责画布、控制卡与数据。
 *
 * 控制卡的按钮由「当前选中了什么」决定：没初始化给初始化，选中分支最新提交给切分支，
 * 选中普通提交给从这里建分支与详情。
 */
class GitPage(
    host: WorkspaceActivity,
    // 由 WorkspaceActivity 传入用于恢复页面状态；本页只用它恢复选中项，
    // 但构造签名要与其余工作区页面保持一致，不能删。
    private val saved: JSONObject,
) : WorkspacePage(host) {
    private companion object {
        /** 提交图分页步长（OCR low #831）：编译期常量，不必每个实例各存一份。 */
        const val GRAPH_PAGE = 400
    }

    override val kind: String = WorkspaceTabs.GIT
    override val title: String = "Git"

    private data class Snapshot(
        val repo: Boolean,
        val branch: String,
        /** 仓库根目录；工作区是仓库子目录时与 host.root 不同。 */
        val repoRoot: String,
        val changes: List<String>,
        val commits: List<Git.Commit>,
        val locals: List<String>,
        val remotes: List<String>,
        /** 已配置的远端名（#96）：remote add 后未 fetch 时 remotes 为空，但它不为空。 */
        val remoteNames: List<String>,
        val stateIgnored: Boolean,
        /** 关键读（status/branch/remote）任一失败（OCR #825）：不得展示成「干净」。 */
        val readFailed: Boolean = false,
    )

    /** 控制卡要展示的一组文案与按钮（data class：内容相同则 AnimatedContent 不重播过渡）。 */
    private data class Control(
        val title: String,
        val subtitle: String?,
        val actions: List<Pair<String, () -> Unit>>,
        val filled: Boolean = true,
    )

    private val pages = GitDetailPages()
    private val detail = pages.state
    private val canvas = GitCanvasState()
    private var control by mutableStateOf<Control?>(null)

    private var snapshot: Snapshot? = null
    private var picked: Git.Commit? = null

    /** 整次读失败（环境未就绪或读抛错）：卡片据此显示失败与「重试」，而不是一直「正在读取」。 */
    private var loadFailed = false

    private val queue =
        GitWorkQueue<Git.Result>(
            root = host.root,
            submit = { work, complete -> host.background(work, complete, onError = { complete(null) }) },
            refresh = ::refresh,
        )

    /**
     * 页面代际：每次隐藏/关闭/切根都自增。
     *
     * 异步 Git 回调只在 Activity destroy 时才被丢弃，页面切走后仍会回来写共享的
     * detail 状态、甚至给用户已经离开的标签弹 sheet（#534）。发起时记下代际，
     * 回调开头比对，不一致就直接丢弃。
     */
    private var generation = 0

    /** 提交图一次取多少条（#89）：点「加载更多」时翻倍。 */
    private var graphLimit = GRAPH_PAGE

    /** 画布上的操作步骤。合并是"选源 → 选目标 → 确认"三段，状态就放在这里。 */
    private var pickingTarget = false
    private var merging = false
    private var mergeSource: String? = null
    private var mergeTarget: String? = null
    private var conflictText: String = ""

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    init {
        canvas.onPick = { commit -> pick(commit) }
        canvas.onClearPick = {
            picked = null
            canvas.selected = null
            rebuildControl()
        }
        // 旧 build() 建好就刷一次控制卡：首次快照异步回来前也显示「正在读取仓库」，
        // 而不是空着底部区域。
        rebuildControl()
    }

    override fun onShown() {
        pages.onShown()
        if (!pages.isOpen) refresh()
    }

    // 离开页面就让在途回调作废：它们回来时不能再写 detail、也不能弹 sheet（#534）。
    override fun onHidden() {
        pages.onHidden()
        generation++
    }

    override fun onClosed() {
        pages.close()
        queue.close()
        generation++
    }

    /** 返回键先退页内一层，再交回容器处理标签历史。 */
    override fun onBack(): Boolean {
        if (!pages.isOpen) return false
        pages.back()
        return true
    }

    override fun subtitle(): String? = snapshot?.branch?.ifEmpty { null }

    override fun saveState(): JSONObject = JSONObject().apply { picked?.let { put("selected", it.hash) } }

    override fun menuItems(): List<String> {
        val items = mutableListOf("刷新")
        val current = snapshot
        if (current != null && current.repo) {
            items += "提交变更"
            items += "分支管理"
            // 没有远端就没有可拉取/推送的对象，菜单不该给出空动作。
            // 按 remote 配置判断而不是 branch -r：刚 remote add 还没 fetch 时后者是空的（#96）。
            if (current.remoteNames.isNotEmpty()) {
                items += "拉取"
                items += "推送"
            }
            if (!current.stateIgnored) items += "忽略 ${Workspaces.STATE_DIR}"
        }
        return items
    }

    override fun onMenuItem(label: String) {
        // 菜单在详情页也能打开；不能用另一个详情直接覆盖尚未确认的输入。
        if (pages.isEditing && (label == "提交变更" || label == "分支管理")) {
            toast("请先确认输入或返回取消")
            return
        }
        when (label) {
            "刷新" -> refresh()
            "提交变更" -> commitDialog()
            "分支管理" -> showBranches()
            "拉取" -> operate("拉取") { root -> Git.pull(host.env, root) }
            "推送" -> operate("推送") { root -> Git.push(host.env, root) }
            else -> if (label.startsWith("忽略")) ignoreStateDir()
        }
    }

    // ---------------------------------------------------------------- 页内下一级

    /** 仅详情读可重放；写队列和画布仍用标签页自己的代际。 */
    private fun <T> loadDetail(
        title: String,
        subtitle: String? = null,
        push: Boolean = false,
        loading: String,
        failure: String,
        work: () -> T,
        then: (T) -> Unit,
    ) {
        val read = Git.serialized(queue.root, work)
        val render = {
            pages.load(loading, failure, { success, error -> host.background(read, success, error) }, then)
        }
        if (push) pages.push(title, subtitle, render) else pages.open(title, subtitle, render)
    }

    private fun bindRows(
        rows: List<SettingRow>,
        keys: Map<String, () -> Unit>,
    ) {
        detail.showRows(rows)
        detail.keys = keys
    }

    // ---------------------------------------------------------------- 刷新

    private fun refresh() {
        if (!queue.beginRead()) return
        // 发起读时记下代际：回调回来时页面已切走/关闭就丢弃这次结果（#534）。
        val token = generation
        loadFailed = false
        host.ensureEnv { ready ->
            if (queue.closed) return@ensureEnv
            if (!ready) {
                queue.endRead()
                // 环境没就绪也是读失败：卡片要能看出失败并重试，而不是一直「正在读取」。
                if (token == generation) {
                    loadFailed = true
                    rebuildControl()
                }
                return@ensureEnv
            }
            host.background(
                work = Git.serialized(queue.root) {
                    val env = host.env
                    val root = queue.root
                    if (!Git.isRepo(env, root)) {
                        Snapshot(false, "", "", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), true)
                    } else {
                        val changes = Git.changesOrNull(env, root)
                        val remoteNames = Git.remotesOrNull(env, root)
                        val branchName = Git.branchOrNull(env, root)
                        Snapshot(
                            repo = true,
                            branch = branchName ?: Git.branch(env, root),
                            repoRoot = Git.repoRoot(env, root),
                            changes = changes ?: emptyList(),
                            commits = Git.graph(env, root, graphLimit),
                            locals = Git.localBranches(env, root),
                            remotes = Git.remoteBranches(env, root),
                            remoteNames = remoteNames ?: emptyList(),
                            stateIgnored = Git.ignoresState(env, root),
                            readFailed = changes == null || remoteNames == null,
                        )
                    }
                },
                then = then@{ result ->
                    queue.endRead()
                    // 页面已切走/关闭：这次读的结果属于上一个页面，丢弃（#534）。
                    if (token != generation) return@then
                    val firstLoad = snapshot == null
                    snapshot = result
                    // 选中项按哈希在新列表里重新认领，刷新不该把用户的选中丢掉。
                    picked = picked?.hash?.let { hash -> result.commits.firstOrNull { it.hash == hash } }
                    canvas.selected = picked?.hash
                    canvas.commits = result.commits
                    if (firstLoad) {
                        canvas.fitTo(result.commits.firstOrNull()?.hash)
                        // 恢复上次选中的提交；之前 saveState 存了 selected 却没人读，
                        // 重建后选中态总是丢。
                        val savedHash = saved.optString("selected")
                        if (savedHash.isNotEmpty()) {
                            val target =
                                result.commits.firstOrNull { it.hash == savedHash }
                                    ?: result.commits.firstOrNull { it.hash.startsWith(savedHash) }
                            if (target != null) {
                                picked = target
                                canvas.selected = target.hash
                                canvas.fitTo(target.hash)
                            }
                        }
                    }
                    rebuildControl()
                },
                onError = onError@{
                    queue.endRead()
                    if (token != generation) return@onError
                    // 读彻底失败：区分于「正在读取」，卡片给出重试入口。
                    loadFailed = true
                    rebuildControl()
                },
            )
        }
    }

    private fun pick(commit: Git.Commit) {
        if (pickingTarget) {
            pickTarget(commit)
            return
        }
        picked = commit
        canvas.selected = commit.hash
        rebuildControl()
    }

    // ---------------------------------------------------------------- 控制卡

    private fun rebuildControl() {
        control = controlState()
    }

    private fun controlState(): Control {
        val current = snapshot
        val selected = picked
        // 选择步骤优先：这时候画布上只该点候选，控制卡只讲这一件事。
        if (merging) {
            return Control(
                title = "正在合并…",
                subtitle = "$mergeSource → $mergeTarget",
                actions = emptyList(),
            )
        }
        if (pickingTarget) {
            return Control(
                title = "选择合并目标",
                subtitle = "源是 $mergeSource。在画布上点另一个分支的最新提交，再确认。",
                actions = listOf("取消" to { cancelMerge() }),
            )
        }
        // 有冲突时 mergeTarget 仍保留（冲突卡要显示源→目标），必须让冲突分支优先，
        // 否则会退回「确认合并」——再点一次只会重复冲突。
        if (mergeTarget != null && conflictText.isEmpty()) {
            return Control(
                title = "确认合并",
                subtitle = "$mergeSource 合并到 $mergeTarget",
                actions =
                    listOf(
                        "确认合并" to { runMerge() },
                        "取消" to {
                            resetMerge()
                            rebuildControl()
                        },
                    ),
            )
        }
        if (conflictText.isNotEmpty()) {
            return Control(
                title = "合并有冲突",
                subtitle = "把 $mergeSource 合并到 $mergeTarget 时冲突。可以自己处理，也可以交给 Agent。",
                actions =
                    listOf(
                        "手动处理" to { showConflict() },
                        "让 Agent 解决" to { handOffToAgent() },
                        "中止合并" to { abortMerge() },
                    ),
            )
        }
        return when {
            current == null -> {
                if (loadFailed) {
                    // 读失败不能一直停在「正在读取」：明确告诉用户失败，并给出重试入口。
                    Control("读取仓库失败", "没能读到仓库状态，可以重试", listOf("重试" to { refresh() }))
                } else {
                    Control("正在读取仓库", queue.root.absolutePath, emptyList())
                }
            }

            !current.repo -> {
                Control(
                    "这个目录还不是 Git 仓库",
                    "初始化之后就能看到提交画布",
                    listOf("初始化仓库" to { operate("初始化") { root -> Git.init(host.env, root) } }),
                )
            }

            selected == null -> {
                val changes = current.changes.size
                val summary =
                    buildString {
                        append("本地 ${current.locals.size} 个分支 · 远端 ${current.remotes.size} 个分支")
                        append(
                            when {
                                current.readFailed -> " · 状态读取失败，请刷新重试"
                                changes == 0 -> " · 工作区干净"
                                else -> " · $changes 个未提交变更"
                            },
                        )
                        // 工作区只是父仓库的子目录时明确说出来：提交范围按本目录收窄，
                        // 但分支与远端仍是整个仓库的，用户需要知道这一点。
                        val repoRoot = current.repoRoot.trimEnd('/')
                        // rev-parse 输出的是 guest 路径（/sdcard/...），宿主路径
                        // （/storage/emulated/0/...）必须先映射再比（OCR #825），
                        // 否则非恒等映射下每个仓库都被误报成「父仓库的子目录」。
                        val workspacePath = host.env.guestPath(queue.root.absolutePath).trimEnd('/')
                        if (repoRoot.isNotEmpty() && repoRoot != workspacePath) {
                            append(" · 父仓库的子目录，提交只包含本目录")
                        }
                        // 截断必须说出来（#89）：否则用户以为图就是全部历史，
                        // 老分支的尖端不在这几百条里时会看起来像分支丢了。
                        if (current.commits.size >= graphLimit) {
                            append(" · 仅显示最近 ${current.commits.size} 条，更早历史未加载")
                        }
                    }
                val baseActions =
                    if (changes > 0) {
                        listOf(
                            "未提交改动" to { showChanges() },
                            "提交" to { commitDialog() },
                            "分支" to { showBranches() },
                        )
                    } else {
                        listOf("分支" to { showBranches() }, "刷新" to { refresh() })
                    }
                Control(
                    title = current.branch.ifEmpty { "游离的 HEAD" },
                    subtitle = summary,
                    actions =
                        if (current.commits.size >= graphLimit) {
                            baseActions + ("加载更多历史" to { loadMoreHistory() })
                        } else {
                            baseActions
                        },
                )
            }

            else -> {
                val tips = branchesAt(selected, current)
                if (tips.isNotEmpty()) {
                    val tip = tips.first()
                    val isCurrent = tip == current.branch
                    val actions = ArrayList<Pair<String, () -> Unit>>(3)
                    if (!isCurrent) actions.add("合并到…" to { startMerge(selected, tip) })
                    actions.add("查看详情" to { showCommit(selected) })
                    if (current.changes.isNotEmpty()) actions.add("未提交改动" to { showChanges() })
                    Control(
                        title = "$tip 的最新提交",
                        subtitle = selected.subject.ifEmpty { selected.hash.take(7) },
                        actions = actions,
                    )
                } else {
                    Control(
                        title = "提交 ${selected.hash.take(7)}",
                        subtitle = "${selected.subject.ifEmpty { "没有提交说明" }} · ${selected.author}",
                        actions =
                            listOf(
                                "与当前分支比" to { compareWithHead(selected) },
                                "从此刻建分支" to { branchFrom(selected.hash) },
                                "查看详情" to { showCommit(selected) },
                            ),
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- 画布选择流

    /** 从某个分支尖端开始：把画布切成"只能点目标"的状态。 */
    private fun startMerge(
        commit: Git.Commit,
        source: String,
    ) {
        val current = snapshot ?: return
        // 候选是所有分支的尖端，但要排除源分支自己——合并到自己没有意义。
        val tips =
            current.commits.filter { row ->
                branchesAt(row, current).any { it != source }
            }
        mergeSource = source
        mergeTarget = null
        conflictText = ""
        pickingTarget = true
        picked = commit
        canvas.selected = commit.hash
        canvas.candidates = tips.map { it.hash }.toSet()
        canvas.dimOthers = true
        rebuildControl()
    }

    /** 第二步：点中的必须是某个分支的最新提交。 */
    private fun pickTarget(commit: Git.Commit) {
        val current = snapshot ?: return
        val targets = branchesAt(commit, current).filter { it != mergeSource }
        if (targets.isEmpty()) {
            toast("请选择某个分支的最新提交")
            return
        }
        mergeTarget = targets.first()
        pickingTarget = false
        picked = commit
        canvas.selected = commit.hash
        canvas.candidates = emptySet()
        canvas.dimOthers = false
        rebuildControl()
    }

    /** 第三步：确认后执行「切到目标分支 → 合并源分支」。 */
    private fun runMerge() {
        val source = mergeSource ?: return
        val target = mergeTarget ?: return
        // 立刻切到"正在合并"：合并可能要几秒，期间按钮不该还能点。
        merging = true
        rebuildControl()
        var conflicts: List<String> = emptyList()
        enqueueWrite(
            action = { root ->
                val result = Git.mergeInto(host.env, root, target, source)
                // 只有真的产生冲突时才进冲突流程；其它失败（切分支失败、钩子失败等）不是冲突。
                conflicts =
                    if (result.ok) {
                        emptyList()
                    } else {
                        runCatching { Git.conflicts(host.env, root) }.getOrDefault(emptyList())
                    }
                result
            },
        ) { result, mayNavigate ->
            merging = false
            when {
                result.ok -> {
                    toast("合并完成")
                    // 合并后目标分支的尖端会变成新的合并提交；先在旧尖端上放一次扩散环，
                    // 让"结果落在哪里"这件事有个明确的视觉落点。
                    val tip =
                        snapshot?.let { current ->
                            current.commits.firstOrNull { row -> branchesAt(row, current).contains(target) }?.hash
                        }
                    resetMerge()
                    if (tip != null) canvas.pulse(tip)
                }

                conflicts.isEmpty() -> {
                    resetMerge()
                    toast("合并失败")
                    if (mayNavigate) showResult("合并失败", result)
                }

                else -> {
                    conflictText = result.output.ifEmpty { "合并失败，没有输出" }
                    pickingTarget = false
                    // 保留 mergeTarget：冲突卡片要显示「源 → 目标」，"让 Agent 解决"
                    // 也靠它定位分支；清空只会让文案出现 null、按钮点了没反应。
                    canvas.candidates = emptySet()
                    canvas.dimOthers = false
                }
            }
            rebuildControl()
            refresh()
        }
    }

    private fun cancelMerge() {
        resetMerge()
        rebuildControl()
    }

    private fun resetMerge() {
        pickingTarget = false
        merging = false
        mergeSource = null
        mergeTarget = null
        conflictText = ""
        canvas.candidates = emptySet()
        canvas.dimOthers = false
    }

    private fun abortMerge() {
        // 合并前已经切到了目标分支，中止只撤销合并本身；分支留在目标上，
        // 这是 git 的正常结果，不额外切回去（切回去会额外改一次工作区）。
        // 走写队列：git merge --abort 会改写 index，必须与其它写串行，避免撞 index.lock；
        // 队列顺带用入队时的代际判断页面是否已切走（#534）。
        enqueueWrite({ root -> Git.mergeAbort(host.env, root) }) { result, mayNavigate ->
            if (!result.ok) {
                if (mayNavigate) showResult("中止合并", result) else toast("中止合并失败")
                return@enqueueWrite
            }
            toast("已中止合并")
            resetMerge()
            rebuildControl()
            refresh()
        }
    }

    /** 冲突交给 Agent：在工作区里新开一个会话，把上下文写清楚再发过去。 */
    private fun handOffToAgent() {
        val source = mergeSource ?: return
        val target = mergeTarget ?: return
        val prompt =
            "工作区仓库 ${queue.root.absolutePath} 正在把分支 $source 合并到 $target，" +
                "产生了冲突。请先跑 git status 看冲突文件，逐个解决并保留两边的意图，" +
                "然后 git add 并用原来的合并提交信息完成这次 merge。解决完告诉我结果。"
        val zc = ZController.get(host)
        toast("正在交给 Agent")
        val request = zc.prepareNewSession()
        zc.newSession(queue.root.absolutePath, request) { ok, message ->
            if (!ok) {
                toast("创建会话失败：$message")
                return@newSession
            }
            zc.send(prompt, expectedSessionId = request.sessionId) { sent, error ->
                toast(if (sent) "已交给 Agent，切到会话可看进度" else "发送失败：$error")
            }
        }
    }

    /** 任意提交与当前分支的差异。 */
    private fun compareWithHead(commit: Git.Commit) {
        loadDetail(
            title = "与 ${snapshot?.branch.orEmpty()} 的差异",
            subtitle = commit.hash.take(8),
            loading = "正在计算差异…",
            failure = "计算差异失败，返回重试",
            work = { Git.diffRange(host.env, queue.root, commit.hash, "HEAD") },
            then = { diff ->
                val text = if (diff.truncated) diff.text + "\n\n（内容过长，已截断）" else diff.text
                detail.showDiff(text)
            },
        )
    }

    private fun showText(
        title: String,
        text: String,
    ) {
        // 压一层而不是清栈：从冲突页点进来时，返回要能回到冲突文件清单。
        pages.push(title) { detail.showCode(text) }
    }

    // ---------------------------------------------------------------- 手动处理冲突

    /** 冲突处理的第一层：文件清单 + 能做的收尾动作。 */
    private fun showConflict() {
        loadDetail(
            title = "合并冲突",
            subtitle = "手动处理",
            push = true,
            loading = "正在读取冲突…",
            failure = "读取冲突失败，返回重试",
            work = { Git.conflicts(host.env, queue.root) },
            then = { files ->
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("冲突文件"))
                if (files.isEmpty()) {
                    rows.add(SettingRow.Value("没有冲突文件了", "可以直接完成合并", ""))
                }
                for (file in files) {
                    rows.add(SettingRow.Value(file, "点开选择保留哪一边", "f:$file"))
                    keys["f:$file"] = { openConflictFile(file) }
                }
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("标记全部已解决", "不改内容，只把改动放进暂存区", "add"))
                keys["add"] = {
                    conflictOp("标记已解决") { root ->
                        val files = Git.conflicts(host.env, root)
                        if (files.isEmpty()) {
                            Git.Result(false, "没有冲突文件")
                        } else {
                            // 只 stage 冲突文件：add -A 会把无关改动一起带进这次合并提交。
                            // 批量 pathspec（OCR #825）：逐文件每个起一次 proot+git，
                            // 几十个冲突要跑几分钟。
                            Git.addFiles(host.env, root, files)
                        }
                    }
                }
                rows.add(SettingRow.Value("完成合并", "用 merge 已经写好的信息提交", "commit"))
                keys["commit"] = {
                    conflictOp("完成合并", finish = true) { root -> Git.commitMerge(host.env, root) }
                }
                rows.add(SettingRow.Value("查看合并输出", "git merge 的原始输出", "out"))
                keys["out"] = { showText("合并输出", conflictText) }
                bindRows(rows, keys)
            },
        )
    }

    /** 第二层：单个冲突文件，整段取一边或直接标记解决。 */
    private fun openConflictFile(file: String) {
        val source = mergeSource.orEmpty()
        loadDetail(
            title = file,
            subtitle = "选择要保留的版本",
            push = true,
            loading = "正在读取冲突内容…",
            failure = "读取冲突内容失败，返回重试",
            work = { Git.conflictSnippet(queue.root, file) },
            then = { text ->
                val rows =
                    listOf(
                        SettingRow.Value("保留当前分支的版本", "ours", "ours"),
                        SettingRow.Value(
                            "保留被合并分支的版本",
                            source.ifEmpty { "theirs" },
                            "theirs",
                        ),
                        SettingRow.Value("只标记已解决", "内容我已在别处改好", "add"),
                    )
                val keys =
                    mapOf<String, () -> Unit>(
                        "ours" to {
                            conflictOp("保留当前分支版本") { root -> Git.takeSide(host.env, root, file, true) }
                        },
                        "theirs" to {
                            conflictOp("保留被合并分支版本") { root -> Git.takeSide(host.env, root, file, false) }
                        },
                        "add" to { conflictOp("标记已解决") { root -> Git.addFile(host.env, root, file) } },
                    )
                bindRows(rows, keys)
                detail.showDiff(text, DiffMode.CONFLICT, clear = false)
            },
        )
    }

    /** 冲突页里的写操作：成功就刷新当前层（或收尾回画布），失败把输出摊开。 */
    private fun conflictOp(
        label: String,
        finish: Boolean = false,
        action: (File) -> Git.Result,
    ) {
        enqueueWrite(action) { result, mayNavigate ->
            if (result.ok) {
                toast("$label 完成")
                if (finish) {
                    resetMerge()
                    if (mayNavigate) pages.close()
                    refresh()
                } else if (mayNavigate) {
                    pages.reload()
                } else {
                    refresh()
                }
            } else if (mayNavigate) {
                pages.push(label, "未能完成") {
                    detail.showCode(result.output.ifEmpty { "没有输出" })
                }
            } else {
                toast("$label 失败")
            }
        }
    }

    // ---------------------------------------------------------------- 分支

    private fun parseRefs(refs: String): List<String> {
        if (refs.isBlank()) return emptyList()
        return refs
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("tag: ") }
            .map { it.removePrefix("HEAD -> ").trim() }
            .filter { it.isNotEmpty() && it != "HEAD" }
    }

    /** 这个提交是哪些本地分支的最新提交。 */
    private fun branchesAt(
        commit: Git.Commit,
        current: Snapshot,
    ): List<String> = parseRefs(commit.refs).filter { current.locals.contains(it) }

    /**
     * 远端管理（#96）：查看已配置的远端与 URL，添加或改写。
     *
     * 之前页面完全没有这个入口，新建仓库只能去终端手敲 git remote add。
     */
    private fun showRemotes() {
        loadDetail(
            title = "远端仓库",
            loading = "正在读取远端…",
            failure = "读取远端失败，返回重试",
            work = {
                val names = Git.remotes(host.env, queue.root)
                names.map { it to Git.remoteUrl(host.env, queue.root, it) }
            },
            then = { list ->
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                if (list.isEmpty()) {
                    rows.add(SettingRow.Header("尚未配置远端"))
                    rows.add(SettingRow.Value("没有远端仓库", "添加 origin 后才能拉取与推送"))
                } else {
                    rows.add(SettingRow.Header("已配置"))
                    list.forEach { (name, url) ->
                        rows.add(SettingRow.Value(name, url.ifEmpty { "读取地址失败" }, "edit:$name"))
                        keys["edit:$name"] = { editRemote(name, url) }
                    }
                }
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("添加远端", "通常填 origin", "add"))
                keys["add"] = { editRemote("origin", "") }
                bindRows(rows, keys)
            },
        )
    }

    /** 添加或改写一个远端地址。 */
    private fun editRemote(
        name: String,
        currentUrl: String,
    ) {
        showInput("远端 $name 的地址", currentUrl.ifEmpty { "https://github.com/" }) { url ->
            operate("保存远端") { root -> Git.setRemote(host.env, root, name, url) }
        }
    }

    /**
     * 加载更多历史（#89）：把上限翻倍后重读。
     *
     * 不做真正的增量分页——git log 的拓扑序在追加更早提交后会重排泳道，
     * 保留旧图再拼接反而会出现错位的连线。这里整张重画，但明确告诉用户在加载。
     */
    private fun loadMoreHistory() {
        // 只有刷新真正能开始才推进上限（OCR #825）：busy 时 refresh 静默返回，
        // 先翻倍会让截断提示与「加载更多」按钮凭空消失；无界翻倍还会让
        // git log 解析与泳道重建膨胀到几万条。封顶 6400。
        if (queue.busy) {
            toast("正在刷新，稍后再试")
            return
        }
        if (graphLimit >= 6400) {
            toast("已达加载上限，请用搜索定位更早历史")
            return
        }
        graphLimit = (graphLimit * 2).coerceAtMost(6400)
        toast("正在加载最近 $graphLimit 条…")
        refresh()
    }

    private fun showBranches() {
        val current = snapshot ?: return
        if (!current.repo) {
            toast("当前目录不是 Git 仓库")
            return
        }
        loadDetail(
            title = "分支",
            subtitle = "当前 ${current.branch}",
            loading = "正在读取分支…",
            failure = "读取分支失败，返回重试",
            work = { Git.localBranches(host.env, queue.root) to Git.remoteBranches(host.env, queue.root) },
            then = { pair ->
                val (locals, remotes) = pair
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("本地"))
                for (name in locals) {
                    val isCurrent = name == current.branch
                    rows.add(SettingRow.Value(name, if (isCurrent) "当前分支" else "", "b:$name"))
                    keys["b:$name"] = { showBranch(name, isCurrent) }
                }
                if (remotes.isNotEmpty()) {
                    rows.add(SettingRow.Header("远端"))
                    for (name in remotes) {
                        rows.add(SettingRow.Value(name, "", "r:$name"))
                        keys["r:$name"] = { showBranch(name, false, remote = true) }
                    }
                }
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("远端仓库", "查看 / 添加 / 修改 origin 地址", "remotes"))
                keys["remotes"] = { showRemotes() }
                rows.add(SettingRow.Value("新建分支（不切换）", "只创建引用，当前分支不变", "new"))
                keys["new"] = {
                    showInput("新建分支（不切换）", "feature") { name ->
                        // checkout = false：只建引用，不静默把 HEAD 切走（#88）。
                        operate("新建分支") { root -> Git.createBranch(host.env, root, name, null, checkout = false) }
                    }
                }
                rows.add(SettingRow.Value("新建并切换", "创建后立即切到新分支", "new_switch"))
                keys["new_switch"] = {
                    showInput("新建并切换", "feature") { name ->
                        operate("新建并切换") { root -> Git.createBranch(host.env, root, name, null, checkout = true) }
                    }
                }
                bindRows(rows, keys)
            },
        )
    }

    private fun showBranch(
        name: String,
        isCurrent: Boolean,
        remote: Boolean = false,
    ) {
        pages.open(
            name,
            when {
                isCurrent -> "当前分支"
                remote -> "远端分支"
                else -> "本地分支"
            },
        )
        if (isCurrent) {
            val rows = listOf(SettingRow.Value("这是当前分支", "检出与删除都不可用", ""))
            bindRows(rows, emptyMap())
            return
        }
        if (remote) {
            // 远端分支不是本地引用：直接 checkout 会进游离 HEAD，删除要 push --delete。
            val rows =
                listOf(
                    SettingRow.Value("检出到本地", "新建同名分支并跟踪它", "checkout"),
                    SettingRow.Value("合并到当前分支", "", "merge"),
                    SettingRow.Value("远端分支", "删除需要推送 --delete，本页不提供", ""),
                )
            bindRows(
                rows,
                mapOf(
                    "checkout" to {
                        operate("检出 $name") { root -> Git.checkoutTracking(host.env, root, name) }
                    },
                    "merge" to { operate("合并 $name") { root -> Git.merge(host.env, root, name, false) } },
                ),
            )
            return
        }
        val rows =
            listOf(
                SettingRow.Value("检出到这个分支", "", "checkout"),
                SettingRow.Value("合并到当前分支", "", "merge"),
                SettingRow.Value("删除分支", "未合并的需要走强制删除", "delete"),
            )
        bindRows(
            rows,
            mapOf(
                "checkout" to { operate("切换到 $name") { root -> Git.checkout(host.env, root, name) } },
                "merge" to { operate("合并 $name") { root -> Git.merge(host.env, root, name, false) } },
                "delete" to { showDeleteBranch(name) },
            ),
        )
    }

    private fun showDeleteBranch(name: String) {
        pages.open("删除分支", name)
        val rows =
            listOf(
                SettingRow.Value("删除", "已合并时才成功", "delete"),
                SettingRow.Value("强制删除", "未合并的提交会丢掉", "force"),
            )
        bindRows(
            rows,
            mapOf(
                "delete" to { runDelete(name, false) },
                "force" to { runDelete(name, true) },
            ),
        )
    }

    private fun runDelete(
        name: String,
        force: Boolean,
    ) {
        operate(if (force) "强制删除" else "删除分支") { root -> Git.deleteBranch(host.env, root, name, force) }
    }

    // ---------------------------------------------------------------- 变更

    private fun showChanges() {
        loadDetail(
            title = "未提交改动",
            subtitle = queue.root.absolutePath,
            loading = "正在读取改动…",
            failure = "读取改动失败，返回重试",
            work = { Git.changes(host.env, queue.root) },
            then = then@{ lines ->
                if (lines.isEmpty()) {
                    detail.showLoading("工作区是干净的，没有未提交的改动。")
                    return@then
                }
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("变更文件"))
                for (line in lines) rows.add(SettingRow.Value(line, "", ""))
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("查看完整 diff", "未跟踪的文件不在 diff 里", "diff"))
                keys["diff"] = { showDiff() }
                rows.add(SettingRow.Value("提交这些变更", "", "commit"))
                keys["commit"] = { commitDialog() }
                bindRows(rows, keys)
            },
        )
    }

    private fun showDiff() {
        loadDetail(
            title = "未提交改动",
            subtitle = "git diff",
            loading = "正在读取改动…",
            failure = "读取改动失败，返回重试",
            work = { Git.diffUncommitted(host.env, queue.root) },
            then = { diff ->
                val text = if (diff.truncated) diff.text + "\n\n（内容过长，已截断）" else diff.text
                detail.showDiff(text)
            },
        )
    }

    private fun commitDialog() {
        val current = snapshot ?: return
        if (!current.repo) {
            toast("当前目录不是 Git 仓库")
            return
        }
        if (current.changes.isEmpty()) {
            toast("没有可提交的变更")
            return
        }
        showInput("提交变更", "更新") { message ->
            operate("提交") { root -> Git.commitAll(host.env, root, message) }
        }
    }

    // ---------------------------------------------------------------- 提交

    private fun showCommit(commit: Git.Commit) {
        loadDetail(
            title = commit.hash.take(8),
            subtitle = commit.subject,
            loading = "正在读取提交内容…",
            failure = "读取提交失败，返回重试",
            work = { Git.show(host.env, queue.root, commit.hash).output to Git.headHash(host.env, queue.root) },
            then = { payload ->
                val output = payload.first
                val head = payload.second
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("提交"))
                rows.add(SettingRow.Value(commit.hash.take(12), commit.subject, ""))
                rows.add(
                    SettingRow.Value(
                        commit.author,
                        timeFormat.format(Date(commit.time * 1000L)),
                        "",
                    ),
                )
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("从此刻建分支", "", "branch"))
                keys["branch"] = { branchFrom(commit.hash) }
                rows.add(SettingRow.Value("检出此提交", "", "checkout"))
                keys["checkout"] = { operate("检出") { root -> Git.checkout(host.env, root, commit.hash) } }
                val isHead = head.isNotEmpty() && commit.hash == head
                if (!isHead) {
                    rows.add(SettingRow.Value("合并到当前分支", "", "merge"))
                    keys["merge"] = { operate("合并") { root -> Git.merge(host.env, root, commit.hash, false) } }
                }
                bindRows(rows, keys)
                detail.appendCode(output)
            },
        )
    }

    private fun branchFrom(start: String) {
        showInput("从此刻建分支（不切换）", "branch-" + start.take(6)) { name ->
            // 从旧提交建分支时尤其不能静默切换：工作区的未提交改动会被带过去（#88）。
            operate("新建分支") { root -> Git.createBranch(host.env, root, name, start, checkout = false) }
        }
    }

    // ---------------------------------------------------------------- 执行

    private fun operate(
        label: String,
        action: (File) -> Git.Result,
    ) {
        enqueueWrite(action) { result, mayNavigate ->
            if (result.ok) {
                toast("$label 完成")
                if (mayNavigate) pages.close()
            } else if (mayNavigate) {
                showResult(label, result)
            } else {
                toast("$label 失败")
            }
            refresh()
        }
    }

    /** 所有写操作都从这里排队：同一时刻只有一个 git 进程能改仓库。 */
    private fun enqueueWrite(
        action: (File) -> Git.Result,
        done: (result: Git.Result, mayNavigate: Boolean) -> Unit,
    ) {
        val token = generation
        // 入队时就固定发起页。换层不撤销写入或画布刷新，只收回操作详情栈的权限。
        val mayNavigate = pages.captureWriteTarget()
        queue.enqueue(action) { result ->
            if (token == generation) {
                // 失败也必须回调 done，复位正在合并等瞬时状态。
                done(result ?: Git.Result(false, "执行失败"), mayNavigate())
                if (result == null) rebuildControl()
            } else {
                // 隐藏后不再弹出详情，但回来时不能仍停在「正在合并…」（#534）。
                resetMerge()
            }
        }
    }

    private fun showResult(
        label: String,
        result: Git.Result,
    ) {
        val view = pages.open(label, if (result.ok) "完成" else "未能完成")
        view.showRows(emptyList())
        view.keys = emptyMap()
        view.appendCode(result.output.ifEmpty { if (result.ok) "完成" else "没有输出" })
    }

    private fun showInput(
        title: String,
        initial: String,
        onDone: (String) -> Unit,
    ) {
        val view = pages.open(title)
        view.showInput(initial) { value ->
            // 空值由 GitDetailPane 就地提示（OCR low #831），能到这里的一定非空。
            pages.close()
            onDone(value)
        }
    }

    private fun ignoreStateDir() {
        enqueueWrite({ root -> Git.Result(appendIgnore(File(root, ".gitignore")), "") }) { result, _ ->
            toast(if (result.ok) "已加入忽略" else "写入失败")
            refresh()
        }
    }

    private fun appendIgnore(file: File): Boolean {
        val entry = Workspaces.STATE_DIR + "/"
        val existing = if (file.isFile) file.readText() else ""
        if (existing.split('\n').any { it.trim() == entry || it.trim() == Workspaces.STATE_DIR }) return true
        val text = if (existing.isEmpty() || existing.endsWith("\n")) existing + entry + "\n" else existing + "\n" + entry + "\n"
        file.writeText(text)
        return true
    }

    // ---------------------------------------------------------------- 界面（Compose）

    @Composable
    override fun Content(backdrop: LayerBackdrop) {
        val scheme = MaterialTheme.colorScheme
        val density = LocalDensity.current
        var controlHeight by remember { mutableIntStateOf(0) }
        LaunchedEffect(controlHeight) {
            // 卡片会挡住画布底部，把遮挡高度告诉画布，它才知道视口下边界在哪。
            canvas.bottomInset = controlHeight + with(density) { 22.dp.toPx() }
        }
        Box(Modifier.fillMaxSize().background(scheme.surface)) {
            if (pages.isOpen) {
                GitDetailPane(
                    state = detail,
                    onBack = pages::back,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                GitCanvas(canvas, Modifier.fillMaxSize())
                Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    AnimatedContent(
                        targetState = control,
                        // 文案相同就不重播过渡（按钮 lambda 每次重建都是新实例，不能靠 data class 相等）。
                        contentKey = { it?.let { c -> Triple(c.title, c.subtitle, c.actions.map { a -> a.first }) } },
                        transitionSpec = {
                            // 新卡从下方 8dp 淡入，旧卡同时淡出：状态切换不该是一下子换掉内容。
                            (fadeIn(tween(Motion.PANEL_MS.toInt())) + slideInVertically { it / 4 }) togetherWith
                                (fadeOut(tween(Motion.SETTLE_MS.toInt())) + slideOutVertically { -it / 6 })
                        },
                        label = "gitControl",
                    ) { state ->
                        if (state != null) {
                            // 过渡期间旧卡还在淡出：禁掉它的按钮，避免点到过期操作（#535）。
                            ControlCard(
                                state = state,
                                enabled = state === control,
                                // 过渡期间旧卡也在淡出并回调高度：只认当前状态，别被旧卡覆盖（OCR medium）。
                                onHeight = { if (state === control) controlHeight = it },
                            )
                        }
                    }
                }
            }
        }
    }

    /** 底部控制卡：标题 + 说明 + 一排胶囊按钮。 */
    @Composable
    @Suppress("FunctionName")
    private fun ControlCard(
        state: Control,
        enabled: Boolean,
        onHeight: (Int) -> Unit,
    ) {
        val scheme = MaterialTheme.colorScheme
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp)
                    .onSizeChanged { onHeight(it.height) },
            shape = RoundedCornerShape(16.dp),
            color = scheme.surfaceContainerLow,
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 14.dp)) {
                Text(
                    text = state.title,
                    color = scheme.onSurface,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!state.subtitle.isNullOrEmpty()) {
                    Text(
                        text = state.subtitle,
                        color = scheme.onSurfaceVariant,
                        fontSize = 12.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                if (state.actions.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 三个按钮时字号收一档，否则中文标签会被截成省略号。
                        val size = if (state.actions.size >= 3) 12.5f else 13.5f
                        state.actions.forEachIndexed { index, action ->
                            WsPillButton(
                                text = action.first,
                                filled = index == 0 && state.filled,
                                fontSize = size,
                                enabled = enabled,
                                modifier = Modifier.weight(1f).height(42.dp),
                            ) {
                                action.second()
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 同一 Git 标签里的所有详情共用一份 [state]。换层、重读或隐藏都要让旧读失效，
 * 否则迟到的结果不只会换掉正文，还会把检出、合并等按钮绑到另一个提交。
 * 主线程持有；[load] 的成功和失败都从 WorkspaceActivity.background 回主线程交付。
 */
internal class GitDetailPages {
    val state = GitDetailState()
    var isOpen by mutableStateOf(false)
        private set

    private class Page(
        val title: String,
        val subtitle: String?,
        val render: () -> Unit,
    )

    private val stack = ArrayDeque<Page>()
    private var generation = 0L
    private var pending = false
    private var hidden = false

    val isEditing: Boolean get() = state.blocks.singleOrNull() is GitDetailBlock.Input

    // 同一标题甚至同一层（压栈再返回）也可能已经换代。输入页中从菜单发起的写
    // 同样不能关闭表单，只有用户确认或返回才结束输入。
    fun captureWriteTarget(): () -> Boolean {
        val token = generation
        return { !hidden && token == generation && !isEditing }
    }

    fun open(
        title: String,
        subtitle: String? = null,
        render: () -> Unit = {},
    ): GitDetailState {
        stack.clear()
        push(title, subtitle, render)
        return state
    }

    fun push(
        title: String,
        subtitle: String? = null,
        render: () -> Unit,
    ) {
        stack.addLast(Page(title, subtitle, render))
        isOpen = true
        reload()
        state.playPageEnter(forward = true)
    }

    fun back() {
        if (stack.size <= 1) {
            close()
            return
        }
        stack.removeLast()
        reload()
        state.playPageEnter(forward = false)
    }

    fun close() {
        invalidate()
        stack.clear()
        isOpen = false
    }

    private fun invalidate() {
        generation++
        pending = false
        state.keys = emptyMap()
        state.blocks.clear()
    }

    fun reload() {
        val page = stack.lastOrNull() ?: return
        invalidate()
        state.setPage(page.title, page.subtitle)
        page.render()
    }

    fun onHidden() {
        hidden = true
        generation++
    }

    fun onShown() {
        if (!hidden) return
        hidden = false
        // 只重放隐藏时尚未完成的读，不重置输入页、已显示的结果或失败提示。
        if (pending) reload()
    }

    fun <T> load(
        loading: String,
        failure: String,
        submit: (success: (T) -> Unit, error: () -> Unit) -> Unit,
        then: (T) -> Unit,
    ) {
        state.showLoading(loading)
        pending = true
        if (hidden) return
        val token = generation

        fun complete(apply: () -> Unit) {
            if (token != generation || !pending) return
            pending = false
            apply()
        }
        submit({ value -> complete { then(value) } }, { complete { state.showLoading(failure) } })
    }
}
