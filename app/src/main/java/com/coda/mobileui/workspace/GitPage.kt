package com.coda.mobileui.workspace

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.coda.mobileui.R
import com.coda.mobileui.SettingRow
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.coda.mobileui.ui.MotionM3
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
 * 列表交给 [GitDetailPane] 按需组合，短操作组复用设置页的 MD3 卡片，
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
        val merge: Git.MergeState = Git.MergeState(),
    )

    /** 控制卡要展示的一组文案与按钮（data class：内容相同则 AnimatedContent 不重播过渡）。 */
    private data class Control(
        val title: String,
        val subtitle: String?,
        val actions: List<Pair<String, () -> Unit>>,
        val icon: Int = R.drawable.ic_pull_request,
        val badge: String = "",
        val error: Boolean = false,
        val selected: Boolean = false,
    )

    private val pages = GitDetailPages()
    private val detail = pages.state
    private val canvas = GitCanvasState()
    private var control by mutableStateOf<Control?>(null)

    private var snapshot: Snapshot? = null
    private var picked: Git.Commit? = null

    /** 整次读失败（环境未就绪或读抛错）：卡片据此显示失败与「重试」，而不是一直「正在读取」。 */
    private var loadFailed by mutableStateOf(false)
    private var refreshing by mutableStateOf(false)
    private var pendingWrites by mutableIntStateOf(0)
    private val writing: Boolean get() = pendingWrites > 0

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
    }

    override fun onShown() {
        pages.onShown()
        // 隐藏期间可能有本页排队的写或外部 git 操作，详情打开时也要更新底层快照。
        refresh()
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
            if (!current.merge.pending) items += "提交变更"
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
        if (label == "刷新" && pages.conflict != null) pages.reload()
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
        conflict: GitDetailPages.Conflict? = null,
        loading: String,
        failure: String,
        work: () -> T,
        then: (T) -> Unit,
    ) {
        val read = Git.serialized(queue.root, work)
        val render = {
            pages.load(loading, failure, { success, error -> host.background(read, success, error) }, then)
        }
        if (push) pages.push(title, subtitle, conflict, render) else pages.open(title, subtitle, render)
    }

    private fun bindRows(
        rows: List<SettingRow>,
        keys: Map<String, () -> Unit>,
        groups: List<GitDetailBlock.Group> = emptyList(),
    ) {
        detail.showRows(rows, groups)
        detail.keys = keys
    }

    // ---------------------------------------------------------------- 刷新

    private fun refresh() {
        if (!queue.beginRead()) return
        // 发起读时记下代际：回调回来时页面已切走/关闭就丢弃这次结果（#534）。
        val token = generation
        refreshing = true
        if (snapshot == null) loadFailed = false
        host.ensureEnv { ready ->
            if (queue.closed) return@ensureEnv
            if (!ready) {
                refreshing = false
                queue.endRead()
                // 环境没就绪也是读失败：卡片要能看出失败并重试，而不是一直「正在读取」。
                if (token == generation) {
                    loadFailed = true
                    rebuildControl()
                }
                return@ensureEnv
            }
            host.background(
                work =
                    Git.serialized(queue.root) {
                        val env = host.env
                        val root = queue.root
                        if (!Git.isRepo(env, root)) {
                            // 已有 .git 时探测失败（如损坏的配置）不能引导用户再 init。
                            check(GitWorkspace.commonDir(root) == null)
                            Snapshot(false, "", "", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), true)
                        } else {
                            // 无法检查索引时保留上一次的冲突卡，绝不以空列表覆盖。
                            val merge = checkNotNull(Git.mergeStateOrNull(env, root))
                            val changes = Git.changesOrNull(env, root)
                            val remoteNames = Git.remotesOrNull(env, root)
                            val branch = Git.branch(env, root)
                            val commits = Git.graphOrNull(env, root, graphLimit)
                            val locals = Git.branchesOrNull(env, root, remote = false)
                            val remotes = Git.branchesOrNull(env, root, remote = true)
                            Snapshot(
                                repo = true,
                                branch = branch,
                                repoRoot = Git.repoRoot(env, root),
                                changes = changes.orEmpty(),
                                commits = commits.orEmpty(),
                                locals = locals.orEmpty(),
                                remotes = remotes.orEmpty(),
                                remoteNames = remoteNames.orEmpty(),
                                stateIgnored = Git.ignoresState(env, root),
                                readFailed =
                                    changes == null || remoteNames == null || branch.isEmpty() ||
                                        commits == null || locals == null || remotes == null,
                                merge = merge,
                            )
                        }
                    },
                then = then@{ result ->
                    refreshing = false
                    queue.endRead()
                    // 页面已切走/关闭：这次读的结果属于上一个页面，丢弃（#534）。
                    if (token != generation) return@then
                    loadFailed = false
                    val firstLoad = snapshot == null
                    val previous = snapshot?.merge
                    if (previous?.head != result.merge.head || previous?.pending != result.merge.pending) resetMerge()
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
                    refreshing = false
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

    private fun controlState(): Control? {
        val current = snapshot ?: return null
        val selected = picked
        // 选择步骤优先：这时候画布上只该点候选，控制卡只讲这一件事。
        if (merging) {
            return Control(
                title = "正在合并…",
                subtitle = "$mergeSource → $mergeTarget",
                actions = emptyList(),
            )
        }
        // 冲突来自索引，不依赖本页是否发起过 merge、是否保留了那一次的命令输出。
        if (current.merge.pending) {
            val merge = current.merge
            val actions = mutableListOf("手动处理" to { showConflict() })
            if (merge.head != null) {
                if (!merge.canFinish) actions += "让 Agent 解决" to { handOffToAgent() }
                // 把控制卡读到的完整合并身份带进写操作；只检查本页对象身份和 writing
                // 不够，外部中止后重新发起的同源合并也必须被拒绝。
                actions += "中止合并" to { abortMerge(merge) }
            }
            return Control(
                title =
                    when {
                        merge.canFinish -> "合并待完成"
                        merge.head != null -> "合并有冲突"
                        else -> "存在未合并的文件"
                    },
                error = !merge.canFinish,
                subtitle =
                    if (merge.canFinish) {
                        "冲突已标记解决，请确认后完成合并。"
                    } else {
                        "${current.branch} · ${merge.files.size} 个文件待处理"
                    },
                actions = actions,
            )
        }
        if (pickingTarget) {
            return Control(
                title = "选择合并目标",
                subtitle = "源是 $mergeSource。在画布上点另一个分支的最新提交，再确认。",
                actions = listOf("取消" to { cancelMerge() }),
            )
        }
        if (mergeTarget != null) {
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
        return when {
            !current.repo -> {
                Control(
                    "这个目录还不是 Git 仓库",
                    queue.root.absolutePath,
                    icon = R.drawable.ic_folder,
                    actions = listOf("初始化仓库" to { operate("初始化") { root -> Git.init(host.env, root) } }),
                )
            }

            selected == null -> {
                val changes = current.changes.size
                val summary =
                    buildString {
                        append("本地分支 ${current.locals.size} · 远端分支 ${current.remotes.size}")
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
                        } else if (current.commits.isNotEmpty()) {
                            append(" · ${current.commits.size} 条提交")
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
                    icon = R.drawable.ic_branch,
                    error = current.readFailed,
                    badge =
                        when {
                            current.readFailed -> "状态读取失败"
                            changes > 0 -> "$changes 项改动"
                            else -> "工作区干净"
                        },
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
                        title = tip,
                        icon = R.drawable.ic_branch,
                        badge = if (isCurrent) "当前分支" else "最新提交",
                        selected = true,
                        subtitle = selected.subject.ifEmpty { selected.hash.take(7) },
                        actions = actions,
                    )
                } else {
                    Control(
                        title = "提交 ${selected.hash.take(7)}",
                        icon = R.drawable.ic_commit,
                        selected = true,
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
        var merge: Git.MergeState? = null

        fun rememberConflict(result: Git.Result) {
            val state = merge?.takeIf { it.pending } ?: return
            snapshot = snapshot?.copy(merge = state, branch = target)
            conflictText = result.output
        }

        enqueueWrite(
            action = { root ->
                val result = Git.mergeInto(host.env, root, target, source)
                if (!result.ok) merge = Git.mergeStateOrNull(host.env, root)
                result
            },
            onStale = { result ->
                // 切页只撤回导航权。保留结果供 onShown 的快照核对，不触碰详情栈。
                merging = false
                mergeTarget = null
                rememberConflict(result)
                rebuildControl()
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

                merge?.pending != true -> {
                    resetMerge()
                    toast("合并失败")
                    if (mayNavigate) showResult("合并失败", result)
                }

                else -> {
                    rememberConflict(result)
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

    private fun abortMerge(expected: Git.MergeState) {
        // 合并前已经切到了目标分支，中止只撤销合并本身；分支留在目标上，
        // 这是 git 的正常结果，不额外切回去（切回去会额外改一次工作区）。
        // 走写队列：git merge --abort 会改写 index，必须与其它写串行，避免撞 index.lock；
        // 队列顺带用入队时的代际判断页面是否已切走（#534）。
        enqueueWrite({ root -> Git.mergeAbort(host.env, root, expected) }) { result, mayNavigate ->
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
        val current = snapshot ?: return
        val source = current.merge.head ?: return
        val target = current.branch
        val prompt =
            "工作区仓库 ${queue.root.absolutePath} 正在把提交 $source 合并到 $target，" +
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
            failure = "计算差异失败",
            work = { Git.diffRange(host.env, queue.root, commit.hash, "HEAD") },
            then = { diff -> detail.showDiff(diff, pages::reload) },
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
            conflict = GitDetailPages.Conflict.LIST,
            loading = "正在读取冲突…",
            failure = "读取冲突失败",
            work = { checkNotNull(Git.mergeStateOrNull(host.env, queue.root)) },
            then = then@{ merge ->
                if (!merge.pending) {
                    detail.showEmpty("当前没有进行中的合并或待处理的冲突")
                    return@then
                }
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("冲突文件"))
                for (file in merge.files) {
                    if (file.startsWith("../")) {
                        rows.add(SettingRow.Value(file, "请在父仓库中处理此文件", ""))
                        continue
                    }
                    rows.add(SettingRow.Value(file, "点开选择保留哪一边", "f:$file"))
                    keys["f:$file"] = { openConflictFile(file) }
                }
                if (merge.canFinish) {
                    rows.add(SettingRow.Value("已无未合并文件", "请确认暂存内容后再完成合并", ""))
                    rows.add(SettingRow.Value("完成合并", "用 merge 已经写好的信息提交整个仓库的合并", "commit"))
                    keys["commit"] = {
                        conflictOp("完成合并", finish = true) {
                            root -> Git.commitMerge(host.env, root, expectedMerge = merge)
                        }
                    }
                } else if (merge.localFiles.isNotEmpty()) {
                    rows.add(SettingRow.Value("标记全部已解决", "仅暂存本目录的冲突文件，请先手动解决内容", "add"))
                    keys["add"] = {
                        resolveConflict("标记已解决", merge) {
                            root -> Git.addFiles(host.env, root, merge.localFiles, merge)
                        }
                    }
                }
                if (conflictText.isNotEmpty()) {
                    rows.add(SettingRow.Value("查看合并输出", "git merge 的原始输出", "out"))
                    keys["out"] = { showText("合并输出", conflictText) }
                }
                bindRows(rows, keys)
            },
        )
    }

    /** 第二层：单个冲突文件，整段取一边或直接标记解决。 */
    private fun openConflictFile(file: String) {
        loadDetail(
            title = file,
            subtitle = "选择要保留的版本",
            push = true,
            conflict = GitDetailPages.Conflict.FILE,
            loading = "正在读取冲突内容…",
            failure = "读取冲突内容失败",
            work = {
                val merge = checkNotNull(Git.mergeStateOrNull(host.env, queue.root))
                if (file in merge.localFiles) merge to checkNotNull(Git.conflictSnippetOrNull(queue.root, file)) else null
            },
            then = then@{ payload ->
                if (payload == null) {
                    detail.showEmpty("此文件已不在冲突列表中")
                    return@then
                }
                val (merge, text) = payload
                val rows =
                    listOf(
                        SettingRow.Value("保留当前分支的版本", "ours", "ours"),
                        SettingRow.Value(
                            "保留被合并分支的版本",
                            "theirs",
                            "theirs",
                        ),
                        SettingRow.Value("只标记已解决", "内容我已在别处改好", "add"),
                    )
                val keys =
                    mapOf<String, () -> Unit>(
                        "ours" to {
                            resolveConflict("保留当前分支版本", merge) {
                                root -> Git.takeSide(host.env, root, file, true, merge)
                            }
                        },
                        "theirs" to {
                            resolveConflict("保留被合并分支版本", merge) {
                                root -> Git.takeSide(host.env, root, file, false, merge)
                            }
                        },
                        "add" to {
                            resolveConflict("标记已解决", merge) {
                                root -> Git.addFile(host.env, root, file, merge)
                            }
                        },
                    )
                bindRows(rows, keys)
                detail.showDiff(text, DiffMode.CONFLICT, clear = false)
            },
        )
    }

    /** 写入前在仓库锁内重新核对。冲突已消失时 checkout --ours 仍会覆盖普通工作区文件。 */
    private fun resolveConflict(
        label: String,
        expected: Git.MergeState,
        action: (File) -> Git.Result,
    ) {
        conflictOp(label) { root ->
            val current = Git.mergeStateOrNull(host.env, root)
            when {
                current == null -> Git.Result(false, "读取冲突失败")
                !current.sameMergeIdentity(expected) || current.files != expected.files ->
                    Git.Result(false, "合并或冲突列表已变化，请刷新后重试")
                else -> action(root)
            }
        }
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
                } else if (mayNavigate) {
                    // 单文件解决后回到清单，避免留在已失效的 ours/theirs 操作页。
                    if (pages.conflict == GitDetailPages.Conflict.FILE) pages.back() else pages.reload()
                }
                refresh()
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
            push = true,
            loading = "正在读取远端…",
            failure = "读取远端失败",
            work = {
                val names = checkNotNull(Git.remotesOrNull(host.env, queue.root))
                names.map { it to Git.remoteUrl(host.env, queue.root, it) }
            },
            then = { list ->
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                val remotes =
                    list.map { (name, url) ->
                        keys["edit:$name"] = { editRemote(name, url) }
                        GitEntry(name, "edit:$name", url.ifEmpty { "读取地址失败" })
                    }
                val group = GitDetailBlock.Group("已配置", remotes, R.drawable.ic_globe, "没有远端仓库，添加后才能拉取与推送")
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("添加远端", "通常填 origin", "add"))
                keys["add"] = { editRemote("origin", "") }
                bindRows(rows, keys, listOf(group))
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
            failure = "读取分支失败",
            work = {
                checkNotNull(Git.branchesOrNull(host.env, queue.root, remote = false)) to
                    checkNotNull(Git.branchesOrNull(host.env, queue.root, remote = true))
            },
            then = { pair ->
                val (locals, remotes) = pair
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                val branches =
                    locals.map { name ->
                        val isCurrent = name == current.branch
                        keys["b:$name"] = { showBranch(name, isCurrent) }
                        GitEntry(name, "b:$name", badge = if (isCurrent) "当前分支" else "")
                    }
                val tracking =
                    remotes.map { name ->
                        keys["r:$name"] = { showBranch(name, false, remote = true) }
                        GitEntry(name, "r:$name")
                    }
                val groups =
                    listOf(
                        GitDetailBlock.Group("本地分支", branches, R.drawable.ic_branch, "暂无本地分支"),
                        GitDetailBlock.Group("远端分支", tracking, R.drawable.ic_globe, "暂无远端分支"),
                    )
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
                bindRows(rows, keys, groups)
            },
        )
    }

    private fun showBranch(
        name: String,
        isCurrent: Boolean,
        remote: Boolean = false,
    ) {
        pages.push(
            name,
            when {
                isCurrent -> "当前分支"
                remote -> "远端分支"
                else -> "本地分支"
            },
        ) { bindBranch(name, isCurrent, remote) }
    }

    private fun bindBranch(
        name: String,
        isCurrent: Boolean,
        remote: Boolean,
    ) {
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
        pages.push("删除分支", name) {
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
            failure = "读取改动失败",
            work = { checkNotNull(Git.changesOrNull(host.env, queue.root)) },
            then = then@{ lines ->
                if (lines.isEmpty()) {
                    detail.showEmpty("工作区干净，没有未提交的改动")
                    return@then
                }
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                val changes = GitDetailBlock.Group("变更文件", lines.map(::gitChangeEntry), R.drawable.ic_file)
                rows.add(SettingRow.Header("操作"))
                rows.add(SettingRow.Value("查看完整 diff", "未跟踪的文件不在 diff 里", "diff"))
                keys["diff"] = { showDiff() }
                rows.add(SettingRow.Value("提交这些变更", "", "commit"))
                keys["commit"] = { commitDialog() }
                bindRows(rows, keys, listOf(changes))
            },
        )
    }

    private fun showDiff() {
        loadDetail(
            title = "未提交改动",
            subtitle = "git diff",
            push = true,
            loading = "正在读取改动…",
            failure = "读取改动失败",
            work = { Git.diffUncommitted(host.env, queue.root) },
            then = { diff -> detail.showDiff(diff, pages::reload) },
        )
    }

    private fun commitDialog() {
        val current = snapshot ?: return
        if (!current.repo) {
            toast("当前目录不是 Git 仓库")
            return
        }
        if (current.merge.pending) {
            toast("请先处理冲突或完成当前合并")
            return
        }
        if (current.changes.isEmpty()) {
            toast(if (current.readFailed || loadFailed) "变更读取失败，请刷新后重试" else "没有可提交的变更")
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
            failure = "读取提交失败",
            work = { Git.show(host.env, queue.root, commit.hash) to Git.headHash(host.env, queue.root) },
            then = then@{ payload ->
                if (!payload.first.ok || payload.second.isEmpty()) {
                    detail.showFailure("读取提交失败", pages::reload)
                    return@then
                }
                val output = payload.first.output
                val head = payload.second
                val rows = mutableListOf<SettingRow>()
                val keys = HashMap<String, () -> Unit>()
                rows.add(SettingRow.Header("提交"))
                rows.add(SettingRow.Value(commit.hash.take(12), commit.refs.ifEmpty { commit.subject }))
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
        onStale: (Git.Result) -> Unit = {},
        done: (result: Git.Result, mayNavigate: Boolean) -> Unit,
    ) {
        val token = generation
        // 入队时就固定发起页。换层不撤销写入或画布刷新，只收回操作详情栈的权限。
        val mayNavigate = pages.captureWriteTarget()
        pendingWrites++
        queue.enqueue(action) { result ->
            pendingWrites--
            if (token == generation) {
                // 失败也必须回调 done，复位正在合并等瞬时状态。
                done(result ?: Git.Result(false, "执行失败"), mayNavigate())
                if (result == null) rebuildControl()
            } else {
                onStale(result ?: Git.Result(false, "执行失败"))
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
        val current = control
        when {
            pages.isOpen -> {
                GitDetailPane(detail, pages::back, writing = writing)
            }

            current == null -> {
                Box(
                    Modifier.fillMaxSize().background(scheme.surface).verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loadFailed) {
                        GitMessage("读取仓库失败", retry = ::refresh)
                    } else {
                        GitMessage("正在读取仓库", loading = true)
                    }
                }
            }

            else -> {
                BoxWithConstraints(Modifier.fillMaxSize().background(scheme.surface)) {
                    // 常驻底部面板单独参与测量，不盖住末行，也不让触摸穿到后面的提交。
                    val panelLimit = maxHeight * 0.60f
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            if (canvas.commits.isEmpty()) {
                                if (loadFailed || snapshot?.readFailed == true) {
                                    GitMessage("未能读取完整的仓库状态", icon = R.drawable.ic_state_error)
                                } else if (snapshot?.repo == true) {
                                    GitMessage("暂无提交，首次提交后会在这里显示历史", icon = R.drawable.ic_commit)
                                } else {
                                    GitMessage("初始化仓库后即可查看提交历史", icon = R.drawable.ic_folder)
                                }
                            } else {
                                GitCanvas(canvas, Modifier.fillMaxSize())
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth().heightIn(max = panelLimit),
                            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                            color = scheme.surfaceContainer,
                        ) {
                            AnimatedContent(
                                targetState = current,
                                // 闭包随刷新重建，仅按可见内容切换。旧面板淡出时不再接收点击。
                                contentKey = { it.copy(actions = emptyList()) to it.actions.map { action -> action.first } },
                                transitionSpec = {
                                    val enter =
                                        fadeIn(tween(Motion.PANEL_MS.toInt(), easing = MotionM3)) +
                                            slideInVertically(tween(Motion.PANEL_MS.toInt(), easing = MotionM3)) { it / 8 }
                                    val exit =
                                        fadeOut(tween(Motion.SETTLE_MS.toInt(), easing = MotionM3)) +
                                            slideOutVertically(tween(Motion.SETTLE_MS.toInt(), easing = MotionM3)) { -it / 12 }
                                    (enter togetherWith exit).using(
                                        SizeTransform { _, _ ->
                                            tween(Motion.PANEL_MS.toInt(), easing = MotionM3)
                                        },
                                    )
                                },
                                label = "gitControl",
                            ) { state -> ControlCard(state) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun ControlCard(state: Control) {
        val scheme = MaterialTheme.colorScheme
        val enabled = state === control && !writing
        val retry = loadFailed || snapshot?.readFailed == true
        val busy = refreshing || writing
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        painterResource(state.icon),
                        contentDescription = null,
                        tint = if (state.error) scheme.error else scheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    state.title,
                    modifier = Modifier.weight(1f),
                    color = if (state.error) scheme.error else scheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!retry) GitBadge(state.badge)
                if (canvas.transformed && canvas.commits.isNotEmpty()) {
                    IconButton(onClick = { canvas.fitTo(canvas.selected) }, enabled = enabled) {
                        Icon(painterResource(R.drawable.ic_anchor), "复位提交图")
                    }
                }
                if (state.selected) {
                    IconButton(onClick = { if (state === control) canvas.onClearPick?.invoke() }, enabled = enabled) {
                        Icon(painterResource(R.drawable.ic_close_lucide), "取消选择")
                    }
                }
            }
            if (retry) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (loadFailed) "刷新失败，显示上次读取的结果" else "仓库状态读取不完整",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = ::refresh, enabled = enabled && !busy) { Text("重试") }
                }
            }
            if (!state.subtitle.isNullOrEmpty()) {
                Text(state.subtitle, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (state.actions.isNotEmpty()) ControlActions(state, enabled)
        }
    }

    /** 字号变大或分屏时换行，而非把「从此刻建分支」「加载更多历史」截成相同的省略号。 */
    @Composable
    @Suppress("FunctionName")
    private fun ControlActions(
        state: Control,
        enabled: Boolean,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            val longest = state.actions.maxOf { it.first.length }
            val cell = (longest * 14f * LocalDensity.current.fontScale + 24f).dp
            val columns = ((maxWidth + 8.dp) / (cell + 8.dp)).toInt().coerceIn(1, state.actions.size)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.actions.chunked(columns).forEachIndexed { row, actions ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        actions.forEachIndexed { index, (label, perform) ->
                            GitButton(label, Modifier.weight(1f), primary = row == 0 && index == 0, enabled = enabled) {
                                if (state === control && !writing) perform()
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
    enum class Conflict { LIST, FILE }

    val state = GitDetailState()
    var isOpen by mutableStateOf(false)
        private set

    private class Page(
        val title: String,
        val subtitle: String?,
        val conflict: Conflict?,
        val render: () -> Unit,
    )

    private val stack = ArrayDeque<Page>()
    private var generation = 0L
    private var pending = false
    private var hidden = false

    val isEditing: Boolean get() = state.blocks.singleOrNull() is GitDetailBlock.Input
    val conflict: Conflict? get() = stack.lastOrNull()?.conflict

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
        push(title, subtitle, render = render)
        return state
    }

    fun push(
        title: String,
        subtitle: String? = null,
        conflict: Conflict? = null,
        render: () -> Unit,
    ) {
        stack.addLast(Page(title, subtitle, conflict, render))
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
        // 冲突可能已在另一标签解决或中止；普通已完成详情、表单和草稿仍保持原样。
        if (pending || conflict != null) reload()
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
        submit({ value -> complete { then(value) } }, { complete { state.showFailure(failure, ::reload) } })
    }
}
