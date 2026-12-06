package com.coda.mobileui.workspace

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.coda.mobileui.R
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZParse
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 概览页：把进行中的任务与仓库最近的提交放在首屏。
 *
 * 打开工作区时默认落在这里，其余标签由此页进入。
 */
class OverviewPage(
    host: WorkspaceActivity,
    // 由 WorkspaceActivity 传入用于恢复页面状态；本页目前不读它，
    // 但构造签名要与其余工作区页面保持一致，不能删（OCR low #551：显式标注）。
    @Suppress("UNUSED_PARAMETER") saved: JSONObject,
) : WorkspacePage(host) {
    private data class Snapshot(
        val repo: Boolean,
        val branch: String,
        val summary: String,
        val commits: List<Git.Commit>,
    )

    override val kind: String = WorkspaceTabs.OVERVIEW
    override val title: String = "概览"
    private lateinit var body: LinearLayout

    /** 任务区块单独成容器：controller 状态变化时只重建它，不动位置卡片与提交列表（#548）。 */
    private var taskBox: LinearLayout? = null

    /** 位置卡片与提交列表各自成容器（OCR #968）：刷新只重建这两块，静态外壳与滚动位置不动。 */
    private var locationBox: LinearLayout? = null
    private var commitsBox: LinearLayout? = null
    private var lastTodos: List<ZParse.ZTodo>? = null
    private var snapshot: Snapshot? = null
    private var loading = false

    /** loading 期间到来的刷新请求不静默丢弃：记一笔，在途请求结束后补跑一次（见 refresh）。 */
    private var refreshPending = false

    /** 加载失败的原因；非空时页面显示错误而不是永远「读取中」（#547）。 */
    private var loadError: String? = null

    /**
     * 页面是否已关闭（容器调过 [onClosed]）。
     *
     * 切根时容器会在 Activity 存活时逐页调 onClosed 并拆掉视图，但已提交的后台任务
     * 仍会回到本页回调；不设这道闸，关闭后的回调会重建游离视图并补跑整条刷新链。
     */
    private var closed = false

    /** 提交时间格式化器复用：只在主线程使用，不必每次重建 30 个实例。 */
    private val commitTime = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private val controller get() = ZController.get(host)
    private val stateListener =
        object : ZController.Listener {
            override fun onStateChanged() {
                // 状态通知非常频繁，整页重建会把滚动位置拉回顶部。
                // 只有任务清单真的变了才重建那一块。
                val todos = controller.todos
                if (todos == lastTodos) return
                renderTasksOnly(todos)
            }
        }

    override fun build(): View {
        val scroll = scrolling()
        body = scrollColumn(scroll)
        buildShell()
        render()
        return scroll
    }

    /**
     * 搭一次静态外壳（OCR #968）。
     *
     * 原来 refresh() 在开始时与完成时各调一次 render()，而 render() 会
     * `body.removeAllViews()`：一次刷新把整列拆了重建两遍，滚动位置回到顶部，
     * 与 controller 状态无关的区块也白白重建。现在外壳只搭一次，刷新只重填
     * 位置卡片与提交列表两个容器。
     */
    private fun buildShell() {
        body.removeAllViews()
        val location = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        locationBox = location
        body.addView(location)
        body.addView(groupSpacing())
        body.addView(groupHeader("任务"))
        // 任务区块装进独立容器：controller 状态变化时只替换它的子视图。
        val box = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        taskBox = box
        body.addView(box)
        renderTasksOnly(controller.todos)
        body.addView(groupSpacing())
        body.addView(groupHeader("最近提交"))
        val commits = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        commitsBox = commits
        body.addView(commits)
        body.addView(groupSpacing())
        body.addView(groupHeader("打开"))
        body.addViews(
            cardGroup(
                listOf(
                    cardRow(R.drawable.ic_folder, "文件", "浏览与管理工作区文件") {
                        host.openPage(WorkspaceTabs.FILES)
                    },
                    cardRow(R.drawable.ic_branch, "Git", "提交图与分支操作") {
                        host.openPage(WorkspaceTabs.GIT)
                    },
                    cardRow(R.drawable.ic_terminal, "终端", "在工作区里开一个终端") {
                        host.openPage(WorkspaceTabs.TERMINAL)
                    },
                ),
            ),
        )
        body.addView(groupSpacing())
    }

    override fun onShown() {
        controller.addListener(stateListener)
        refresh()
        // 兜底：WorkspaceActivity.onDestroy 不会调 onClosed()，而 ZController 是应用级
        // 单例，不注销会让本页与 Activity 在退出后仍被控制器持有（泄漏 + 离屏重渲染）。
        host.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    controller.removeListener(stateListener)
                    owner.lifecycle.removeObserver(this)
                }
            },
        )
    }

    override fun onHidden() {
        controller.removeListener(stateListener)
    }

    override fun onClosed() {
        // 置闸：本页不再接收任何后台回调（见 refresh 的 then/onError 守卫）。
        closed = true
        controller.removeListener(stateListener)
    }

    override fun subtitle(): String? = snapshot?.branch?.ifEmpty { null }

    override fun menuItems(): List<String> = listOf("切换工作区目录", "刷新")

    override fun onMenuItem(label: String) {
        when (label) {
            "切换工作区目录" -> pickRoot()
            "刷新" -> refresh()
        }
    }

    private fun pickRoot() {
        DirectoryPicker.show(host, "选择工作区目录", host.root) { host.switchRoot(it) }
    }

    private fun refresh() {
        if (loading) {
            // 记录一次挂起刷新：在途请求结束（含结果被丢弃的守卫分支）后再补跑一遍，
            // 避免这次请求静默丢失、页面停在旧数据上。
            refreshPending = true
            return
        }
        loading = true
        loadError = null
        render()
        host.ensureEnv { ready ->
            if (!ready) {
                loading = false
                loadError = "Linux 环境未就绪，无法读取仓库信息"
                // 同 Git 失败路径：出错时不再保留上一个仓库的旧提交列表。
                snapshot = null
                render()
                runPendingRefresh()
                return@ensureEnv
            }
            // 在主线程先钉住本次要读的目录：任务执行期间用户可能切换根目录，
            // 回调里再取 host.root 会把另一个仓库的结果渲染到当前页（#547）。
            val env = host.env
            val root = host.root
            host.background(
                work = {
                    if (!Git.isRepo(env, root)) {
                        Snapshot(false, "", "", emptyList())
                    } else {
                        Snapshot(true, Git.branch(env, root), Git.summarize(env, root), Git.graph(env, root, 30))
                    }
                },
                then = then@{ result ->
                    // 页面已关闭（切根时容器已调 onClosed）：结果属于已拆掉的页，
                    // 不再重建视图、也不补跑刷新，避免在游离容器上做无用功。
                    if (closed) return@then
                    // 目录已被切换：这次结果属于另一个仓库，丢弃而不是渲染到当前页。
                    if (root == host.root) {
                        loading = false
                        loadError = null
                        snapshot = result
                        render()
                        runPendingRefresh()
                    } else {
                        loading = false
                        runPendingRefresh()
                    }
                },
                // 不传 onError 的话，任何 Git 异常都会让 loading 永远为 true，
                // refresh 的守卫把刷新能力锁死，页面永久停在「读取中」（#547）。
                onError = onError@{
                    // 页面已关闭：过期回调不再弹错误、也不补跑刷新。
                    if (closed) return@onError
                    // 目录已被切换：过期仓库的报错不能盖到当前页（与 then 同样的守卫）。
                    if (root == host.root) {
                        loading = false
                        loadError = "读取仓库信息失败，可从右上角菜单重试"
                        // 失败时清掉旧快照：否则错误卡片旁边仍渲染上一个仓库
                        // 的提交列表，报错与陈旧数据同屏互相矛盾。
                        snapshot = null
                        render()
                        runPendingRefresh()
                    } else {
                        loading = false
                        runPendingRefresh()
                    }
                },
            )
        }
    }

    /** 在途请求收尾后补跑挂起的刷新；此刻 loading 已为 false，不会形成排队链。 */
    private fun runPendingRefresh() {
        if (!refreshPending) return
        refreshPending = false
        refresh()
    }

    private fun render() {
        if (!::body.isInitialized) return
        // 只重填与数据相关的两块（OCR #968）：静态外壳、任务区块与滚动位置都不动。
        val location = locationBox ?: return
        location.removeAllViews()
        location.addView(locationCard())
        val commits = commitsBox ?: return
        commits.removeAllViews()
        renderCommits()
    }

    private fun locationCard(): View {
        val current = snapshot
        val err = loadError
        val detail =
            when {
                err != null -> err
                current == null -> if (loading) "读取中…" else "尚未读取"
                current.repo -> "${current.branch} · ${current.summary}"
                else -> "当前目录不是 Git 仓库"
            }
        return infoCard(
            R.drawable.ic_folder,
            host.root.name.ifEmpty { host.root.absolutePath },
            listOf(host.root.absolutePath, detail),
            click = { pickRoot() },
        )
    }

    /** 只重建任务区块；其余部分与 controller 状态无关，保持原样以免滚动位置被重置。 */
    private fun renderTasksOnly(todos: List<ZParse.ZTodo>) {
        // 存内容快照而不是同一个可变 list 的引用（OCR high）：controller 原地增删时
        // 下面的 == 会因同一实例直接判定相等，任务区块永远不再刷新。
        lastTodos = todos.toList()
        val box = taskBox ?: return
        box.removeAllViews()
        if (todos.isEmpty()) {
            box.addView(hint("没有进行中的任务"))
            return
        }
        val rows =
            todos.map { todo ->
                // OCR low #549：图标与文案原本是两个独立 when，容易只改一处；
                // 合并成一次映射，解构出两者。
                val (icon, statusText) =
                    when (todo.status) {
                        "completed", "done" -> R.drawable.ic_state_done to "已完成"
                        "in_progress", "running" -> R.drawable.ic_state_current to "进行中"
                        "failed", "error" -> R.drawable.ic_state_error to "失败"
                        else -> R.drawable.ic_state_pending to "待开始"
                    }
                // 任务行只展示状态，不再把「点哪都开终端」当成唯一动作。
                cardRow(icon, todo.content, statusText, null, 56)
            }
        // 仍用 cardGroup 保持与其它区块一致的卡片外观，只是挂到任务容器下。
        box.addViews(cardGroup(rows))
    }

    private fun renderCommits() {
        val target = commitsBox ?: return
        val list = snapshot?.commits.orEmpty()
        if (list.isEmpty()) {
            target.addView(hint(if (loading) "读取中…" else "没有可展示的提交"))
            return
        }
        val formatter = commitTime
        val rows =
            list.map { commit ->
                val detail =
                    commit.hash.take(8) + " · " + commit.author +
                        if (commit.refs.isEmpty()) "" else " · " + commit.refs
                cardRow(
                    R.drawable.ic_commit,
                    commit.subject.ifEmpty { commit.hash.take(7) },
                    detail,
                    formatter.format(Date(commit.time * 1000L)),
                    64,
                ) {
                    showCommit(commit)
                }
            }
        target.addViews(cardGroup(rows))
    }

    private fun showCommit(commit: Git.Commit) {
        // 同样在主线程钉住目录，并给出失败回调：否则 Git.show 抛异常时
        // 表现为「点了没反应」，既不弹面板也不报错（#547）。
        val env = host.env
        val root = host.root
        host.background(
            work = { Git.show(env, root, commit.hash) },
            then = then@{ result ->
                // 目录已切换：不要把另一个仓库的提交详情弹到当前页。
                if (root != host.root) return@then
                // Git.run 把 stderr 并进 stdout，非 0 退出时输出是 `fatal: ...`，
                // 不能当提交内容渲染；未成功就报错，与 diffUncommitted 的 data() 口径一致。
                if (!result.ok) {
                    android.widget.Toast
                        .makeText(host, "读取提交详情失败", android.widget.Toast.LENGTH_SHORT)
                        .show()
                    return@then
                }
                val sheet = sheet().title(commit.hash.take(8)).subtitle(commit.subject)
                sheet.content { col ->
                    col.addView(monoLabel(result.output.ifEmpty { "没有内容" }, 12f, onSurfaceVariant))
                }
                sheet.show()
            },
            onError = {
                // 与 then 同样的守卫：目录已切换时，过期仓库的失败不该在当前页弹提示。
                if (root == host.root) {
                    android.widget.Toast
                        .makeText(host, "读取提交详情失败", android.widget.Toast.LENGTH_SHORT)
                        .show()
                }
            },
        )
    }

    /** 分组内的空态提示：与卡片同一档留白，不抢视线。 */
    private fun hint(text: String): TextView =
        label(text, 13f, onSurfaceVariant).apply {
            setPadding(dp(32f), dp(2f), dp(16f), dp(10f))
        }
}
