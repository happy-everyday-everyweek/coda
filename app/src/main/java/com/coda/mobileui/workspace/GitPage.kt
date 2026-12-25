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

    private val detail = GitDetailState()
    private val canvas = GitCanvasState()
    private var control by mutableStateOf<Control?>(null)
    private var detailOpen by mutableStateOf(false)

    private var snapshot: Snapshot? = null
    private var picked: Git.Commit? = null
    private var busy = false

    /** 整次读失败（环境未就绪或读抛错）：卡片据此显示失败与「重试」，而不是一直「正在读取」。 */
    private var loadFailed = false

    /** 一次只跑一个 Git 写操作：拉取/提交/切分支同时跑会撞 index.lock。 */
    private data class WriteOp(
        val label: String,
        val action: () -> Git.Result,
        val done: (Git.Result) -> Unit,
    )

    private val writeQueue = ArrayDeque<WriteOp>()
    private var writing = false

    /** 写操作进行期间被挂起的刷新；队列排空后补跑，避免读到写了一半的状态（#533）。 */
    private var refreshPending = false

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

    /**
     * 当前是否仍是活动页且未离开；迟到回调据此判断要不要落地。
     *
     * 页内详情的状态对象始终随页面存在（旧实现里视图建好即已附着），
     * 所以只用代际判断：onHidden/onClosed 都会让它自增（#534）。
     */
    private fun stale(token: Int): Boolean = token != generation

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
        if (detailOpen) return
        refresh()
    }

    // 离开页面就让在途回调作废：它们回来时不能再写 detail、也不能弹 sheet（#534）。
    override fun onHidden() {
        generation++
    }

    override fun onClosed() {
        generation++
    }

    /** 返回键先退页内一层，再交回容器处理标签历史。 */
    override fun onBack(): Boolean {
        if (!detailOpen) return false
        backPage()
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
        when (label) {
            "刷新" -> refresh()
            "提交变更" -> commitDialog()
            "分支管理" -> showBranches()
            "拉取" -> operate("拉取") { Git.pull(host.env, host.root) }
            "推送" -> operate("推送") { Git.push(host.env, host.root) }
            else -> if (label.startsWith("忽略")) ignoreStateDir()
        }
    }

    // ---------------------------------------------------------------- 页内下一级

    /** 页内的一层：标题与重放方式。返回时重新执行 [render] 即可回到上一层。 */
    private class Page(
        val title: String,
        val subtitle: String?,
        val render: () -> Unit,
    )

    private val pages = ArrayDeque<Page>()

    /** 进入一级页（清空更深的层级）。 */
    private fun openDetail(
        title: String,
        subtitle: String? = null,
    ): GitDetailState {
        pages.clear()
        return pushPage(title, subtitle) { }
    }

    /** 压一层并发起渲染。用于冲突处理这种需要多级返回的地方。 */
    private fun pushPage(
        title: String,
        subtitle: String? = null,
        render: () -> Unit,
    ): GitDetailState {
        detailOpen = true
        detail.setPage(title, subtitle)
        detail.keys = emptyMap()
        pages.addLast(Page(title, subtitle, render))
        render()
        detail.playPageEnter(forward = true)
        return detail
    }

    /** 返回一层；已经在最外层就直接回画布。 */
    private fun backPage() {
        if (pages.size <= 1) {
            closeDetail()
            return
        }
        pages.removeLast()
        val previous = pages.last()
        detail.setPage(previous.title, previous.subtitle)
        previous.render()
        detail.playPageEnter(forward = false)
    }

    private fun closeDetail() {
        if (!detailOpen) return
        detailOpen = false
        pages.clear()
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
        // 写队列还没排空时不能读：会读到写了一半的 index/引用，甚至撞 index.lock。
        // 记一个待刷新标记，等最后一个写操作结束后补跑，而不是静默丢弃（#533）。
        if (writing || writeQueue.isNotEmpty()) {
            refreshPending = true
            return
        }
        if (busy) return
        busy = true
        // 发起读时记下代际：回调回来时页面已切走/关闭就丢弃这次结果（#534）。
        val token = generation
        loadFailed = false
        host.ensureEnv { ready ->
            if (!ready) {
                busy = false
                // 读期间入队的写不能就此搁死（OCR #825 配套）。
                if (!writing && writeQueue.isNotEmpty()) drainWrites()
                // 环境没就绪也是读失败：卡片要能看出失败并重试，而不是一直「正在读取」。
                if (token == generation) {
                    loadFailed = true
                    rebuildControl()
                }
                return@ensureEnv
            }
            host.background(
                work = {
                    val env = host.env
                    val root = host.root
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
                    busy = false
                    // 读期间入队的写现在可以启动（OCR #825 配套）。
                    if (!writing && writeQueue.isNotEmpty()) drainWrites()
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
                    busy = false
                    if (!writing && writeQueue.isNotEmpty()) drainWrites()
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
                    Control("正在读取仓库", host.root.absolutePath, emptyList())
                }
            }

            !current.repo -> {
                Control(
                    "这个目录还不是 Git 仓库",
                    "初始化之后就能看到提交画布",
                    listOf("初始化仓库" to { operate("初始化") { Git.init(host.env, host.root) } }),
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
                        val workspacePath = host.env.guestPath(host.root.absolutePath).trimEnd('/')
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
            "合并",
            action = {
                val result = Git.mergeInto(host.env, host.root, target, source)
                // 只有真的产生冲突时才进冲突流程；其它失败（切分支失败、钩子失败等）不是冲突。
                conflicts =
                    if (result.ok) {
                        emptyList()
                    } else {
                        runCatching { Git.conflicts(host.env, host.root) }.getOrDefault(emptyList())
                    }
                result
            },
        ) { result ->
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
                    showResult("合并失败", result)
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
        enqueueWrite("中止合并", { Git.mergeAbort(host.env, host.root) }) { result ->
            if (!result.ok) {
                showResult("中止合并", result)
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
            "工作区仓库 ${host.root.absolutePath} 正在把分支 $source 合并到 $target，" +
                "产生了冲突。请先跑 git status 看冲突文件，逐个解决并保留两边的意图，" +
                "然后 git add 并用原来的合并提交信息完成这次 merge。解决完告诉我结果。"
        val zc = ZController.get(host)
        toast("正在交给 Agent")
        zc.newSession(host.root.absolutePath) { ok, message ->
            if (!ok) {
                toast("创建会话失败：$message")
                return@newSession
            }
            zc.send(prompt) { sent, error ->
                toast(if (sent) "已交给 Agent，切到会话可看进度" else "发送失败：$error")
            }
        }
    }

    /** 任意提交与当前分支的差异。 */
    private fun compareWithHead(commit: Git.Commit) {
        val view = openDetail("与 ${snapshot?.branch.orEmpty()} 的差异", commit.hash.take(8))
        view.showLoading("正在计算差异…")
        val token = generation
        host.background(
            work = { Git.diffRange(host.env, host.root, commit.hash, "HEAD") },
            then = { diff ->
                // 页面已切走/关闭：结果属于上一个页面，丢弃而不是写进共享 detail（#534）。
                if (!stale(token)) {
                    val text = if (diff.truncated) diff.text + "\n\n（内容过长，已截断）" else diff.text
                    view.showDiff(text)
                }
            },
            onError = { if (!stale(token)) view.showLoading("计算差异失败，返回重试") },
        )
    }

    private fun showText(
        title: String,
        text: String,
    ) {
        // 压一层而不是清栈：从冲突页点进来时，返回要能回到冲突文件清单。
        pushPage(title) { detail.showCode(text) }
    }

    // ---------------------------------------------------------------- 手动处理冲突

    /** 冲突处理的第一层：文件清单 + 能做的收尾动作。 */
    private fun showConflict() {
        pushPage("合并冲突", "手动处理") { renderConflict() }
    }

    private fun renderConflict() {
        detail.showLoading("正在读取冲突…")
        val token = generation
        host.background(
            work = { Git.conflicts(host.env, host.root) },
            then = then@{ files ->
                if (stale(token)) return@then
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
                    conflictOp("标记已解决") {
                        val files = Git.conflicts(host.env, host.root)
                        if (files.isEmpty()) {
                            Git.Result(false, "没有冲突文件")
                        } else {
                            // 只 stage 冲突文件：add -A 会把无关改动一起带进这次合并提交。
                            // 批量 pathspec（OCR #825）：逐文件每个起一次 proot+git，
                            // 几十个冲突要跑几分钟。
                            Git.addFiles(host.env, host.root, files)
                        }
                    }
                }
                rows.add(SettingRow.Value("完成合并", "用 merge 已经写好的信息提交", "commit"))
                keys["commit"] = {
                    conflictOp("完成合并", finish = true) { Git.commitMerge(host.env, host.root) }
                }
                rows.add(SettingRow.Value("查看合并输出", "git merge 的原始输出", "out"))
                keys["out"] = { showText("合并输出", conflictText) }
                bindRows(rows, keys)
            },
            onError = { if (!stale(token)) detail.showLoading("读取冲突失败，返回重试") },
        )
    }

    /** 第二层：单个冲突文件，整段取一边或直接标记解决。 */
    private fun openConflictFile(file: String) {
        pushPage(file, "选择要保留的版本") { renderConflictFile(file) }
    }

    private fun renderConflictFile(file: String) {
        detail.showLoading("正在读取冲突内容…")
        val source = mergeSource.orEmpty()
        val token = generation
        host.background(
            work = { Git.conflictSnippet(host.root, file) },
            then = then@{ text ->
                if (stale(token)) return@then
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
                            conflictOp("保留当前分支版本") { Git.takeSide(host.env, host.root, file, true) }
                        },
                        "theirs" to {
                            conflictOp("保留被合并分支版本") { Git.takeSide(host.env, host.root, file, false) }
                        },
                        "add" to { conflictOp("标记已解决") { Git.addFile(host.env, host.root, file) } },
                    )
                bindRows(rows, keys)
                detail.showDiff(text, DiffMode.CONFLICT, clear = false)
            },
            onError = { if (!stale(token)) detail.showLoading("读取冲突内容失败，返回重试") },
        )
    }

    /** 冲突页里的写操作：成功就刷新当前层（或收尾回画布），失败把输出摊开。 */
    private fun conflictOp(
        label: String,
        finish: Boolean = false,
        action: () -> Git.Result,
    ) {
        enqueueWrite(label, action) { result ->
            if (result.ok) {
                toast("$label 完成")
                if (finish) {
                    resetMerge()
                    closeDetail()
                    refresh()
                } else {
                    pages.lastOrNull()?.render?.invoke()
                }
            } else {
                pushPage(label, "未能完成") {
                    detail.showCode(result.output.ifEmpty { "没有输出" })
                }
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
        val view = openDetail("远端仓库")
        view.showLoading("正在读取远端…")
        val token = generation
        host.background(
            work = {
                val names = Git.remotes(host.env, host.root)
                names.map { it to Git.remoteUrl(host.env, host.root, it) }
            },
            then = then@{ list ->
                if (stale(token)) return@then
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
            onError = { if (!stale(token)) view.showLoading("读取远端失败，返回重试") },
        )
    }

    /** 添加或改写一个远端地址。 */
    private fun editRemote(
        name: String,
        currentUrl: String,
    ) {
        showInput("远端 $name 的地址", currentUrl.ifEmpty { "https://github.com/" }) { url ->
            operate("保存远端") { Git.setRemote(host.env, host.root, name, url) }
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
        if (busy || writing || writeQueue.isNotEmpty()) {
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
        val view = openDetail("分支", "当前 ${current.branch}")
        view.showLoading("正在读取分支…")
        val token = generation
        host.background(
            work = { Git.localBranches(host.env, host.root) to Git.remoteBranches(host.env, host.root) },
            then = then@{ pair ->
                if (stale(token)) return@then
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
                        operate("新建分支") { Git.createBranch(host.env, host.root, name, null, checkout = false) }
                    }
                }
                rows.add(SettingRow.Value("新建并切换", "创建后立即切到新分支", "new_switch"))
                keys["new_switch"] = {
                    showInput("新建并切换", "feature") { name ->
                        operate("新建并切换") { Git.createBranch(host.env, host.root, name, null, checkout = true) }
                    }
                }
                bindRows(rows, keys)
            },
            onError = { if (!stale(token)) view.showLoading("读取分支失败，返回重试") },
        )
    }

    private fun showBranch(
        name: String,
        isCurrent: Boolean,
        remote: Boolean = false,
    ) {
        openDetail(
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
                        operate("检出 $name") { Git.checkoutTracking(host.env, host.root, name) }
                    },
                    "merge" to { operate("合并 $name") { Git.merge(host.env, host.root, name, false) } },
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
                "checkout" to { operate("切换到 $name") { Git.checkout(host.env, host.root, name) } },
                "merge" to { operate("合并 $name") { Git.merge(host.env, host.root, name, false) } },
                "delete" to { showDeleteBranch(name) },
            ),
        )
    }

    private fun showDeleteBranch(name: String) {
        openDetail("删除分支", name)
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
        operate(if (force) "强制删除" else "删除分支") { Git.deleteBranch(host.env, host.root, name, force) }
    }

    // ---------------------------------------------------------------- 变更

    private fun showChanges() {
        val view = openDetail("未提交改动", host.root.absolutePath)
        view.showLoading("正在读取改动…")
        val token = generation
        host.background(
            work = { Git.changes(host.env, host.root) },
            then = then@{ lines ->
                if (stale(token)) return@then
                if (lines.isEmpty()) {
                    view.showLoading("工作区是干净的，没有未提交的改动。")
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
            onError = { if (!stale(token)) view.showLoading("读取改动失败，返回重试") },
        )
    }

    private fun showDiff() {
        val view = openDetail("未提交改动", "git diff")
        view.showLoading("正在读取改动…")
        val token = generation
        host.background(
            work = { Git.diffUncommitted(host.env, host.root) },
            then = then@{ diff ->
                if (stale(token)) return@then
                val text = if (diff.truncated) diff.text + "\n\n（内容过长，已截断）" else diff.text
                view.showDiff(text)
            },
            onError = { if (!stale(token)) view.showLoading("读取改动失败，返回重试") },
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
            operate("提交") { Git.commitAll(host.env, host.root, message) }
        }
    }

    // ---------------------------------------------------------------- 提交

    private fun showCommit(commit: Git.Commit) {
        val view = openDetail(commit.hash.take(8), commit.subject)
        view.showLoading("正在读取提交内容…")
        val token = generation
        host.background(
            work = { Git.show(host.env, host.root, commit.hash).output to Git.headHash(host.env, host.root) },
            then = then@{ payload ->
                if (stale(token)) return@then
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
                keys["checkout"] = { operate("检出") { Git.checkout(host.env, host.root, commit.hash) } }
                val isHead = head.isNotEmpty() && commit.hash == head
                if (!isHead) {
                    rows.add(SettingRow.Value("合并到当前分支", "", "merge"))
                    keys["merge"] = { operate("合并") { Git.merge(host.env, host.root, commit.hash, false) } }
                }
                bindRows(rows, keys)
                view.appendCode(output)
            },
            onError = { if (!stale(token)) view.showLoading("读取提交失败，返回重试") },
        )
    }

    private fun branchFrom(start: String) {
        showInput("从此刻建分支（不切换）", "branch-" + start.take(6)) { name ->
            // 从旧提交建分支时尤其不能静默切换：工作区的未提交改动会被带过去（#88）。
            operate("新建分支") { Git.createBranch(host.env, host.root, name, start, checkout = false) }
        }
    }

    // ---------------------------------------------------------------- 执行

    private fun operate(
        label: String,
        action: () -> Git.Result,
    ) {
        enqueueWrite(label, action) { result ->
            if (result.ok) {
                toast("$label 完成")
                closeDetail()
            } else {
                showResult(label, result)
            }
            refresh()
        }
    }

    /** 所有写操作都从这里排队：同一时刻只有一个 git 进程能改仓库。 */
    private fun enqueueWrite(
        label: String,
        action: () -> Git.Result,
        done: (Git.Result) -> Unit,
    ) {
        // 代际在入队时捕获（OCR #825）：写完成时页面已切走/关闭的话，
        // done 里的 closeDetail/showResult/pushPage 不得再动本页详情栈。
        val token = generation
        writeQueue.addLast(
            WriteOp(label, action) { result ->
                if (token == generation) {
                    done(result)
                } else {
                    // 页面已切走：UI 不再更新，但本页的瞬时状态必须复位，
                    // 否则回来时仍停在「正在合并…」、没有可点的按钮，画布也一直变暗（#534）。
                    resetMerge()
                }
            },
        )
        // 读还在途时不启动写（OCR #825）：git status 自己也拿 index.lock，
        // 单向串行化挡不住读写相撞。读完成后 refreshPending 补跑 drain。
        if (!writing && !busy) drainWrites()
    }

    private fun drainWrites() {
        val op = writeQueue.removeFirstOrNull()
        if (op == null) {
            writing = false
            // 队列排空即代表没有在途写，busy 必须一起清掉：否则之后所有 refresh()
            // 都会在 `if (busy) return` 处静默返回，写过一次之后页面就永久陈旧（#533）。
            busy = false
            // 写期间被挂起的刷新在这里补跑：此时仓库已静止，读到的才是一致状态（#533）。
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
            return
        }
        writing = true
        busy = true
        host.background(
            work = op.action,
            then = { result ->
                // busy 交给 drainWrites 统一管理：这里提前置 false 会让 done 里的
                // refresh 与下一个写操作并发（#533）。
                op.done(result)
                drainWrites()
            },
            onError = {
                // 失败也必须回调 done：调用方靠它复位 merging/busy 这类状态，
                // 少一次回调界面就永久停在「正在合并…」上，按钮再也点不动。
                op.done(Git.Result(false, "执行失败"))
                rebuildControl()
                drainWrites()
            },
        )
    }

    private fun showResult(
        label: String,
        result: Git.Result,
    ) {
        val view = openDetail(label, if (result.ok) "完成" else "未能完成")
        view.showRows(emptyList())
        view.keys = emptyMap()
        view.appendCode(result.output.ifEmpty { if (result.ok) "完成" else "没有输出" })
    }

    private fun showInput(
        title: String,
        initial: String,
        onDone: (String) -> Unit,
    ) {
        val view = openDetail(title)
        view.showInput(initial) { value ->
            // 空值由 GitDetailPane 就地提示（OCR low #831），能到这里的一定非空。
            closeDetail()
            onDone(value)
        }
    }

    private fun ignoreStateDir() {
        val file = File(host.root, ".gitignore")
        host.background(
            work = { runCatching { appendIgnore(file) }.getOrDefault(false) },
            then = { ok ->
                toast(if (ok) "已加入忽略" else "写入失败")
                refresh()
            },
        )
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
        val bottom = with(density) { host.bottomBarHeight().toDp() }
        var controlHeight by remember { mutableIntStateOf(0) }
        LaunchedEffect(controlHeight) {
            // 卡片会挡住画布底部，把遮挡高度告诉画布，它才知道视口下边界在哪。
            canvas.bottomInset = controlHeight + with(density) { 22.dp.toPx() }
        }
        Box(Modifier.fillMaxSize().background(scheme.surface).padding(bottom = bottom)) {
            if (detailOpen) {
                GitDetailPane(
                    state = detail,
                    onBack = { backPage() },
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
