package com.coda.mobileui.workspace

import android.app.Activity
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.coda.mobileui.CodaSheet
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.WorkspaceRoots
import java.io.File

/**
 * 目录选择器：在卡片里逐级浏览目录，选定后回调。
 *
 * 只列目录，不做任何写入，避免误选到不可写的位置。
 */
object DirectoryPicker {
    fun show(
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        val sheet = CodaSheet(activity)
        bind(sheet, activity, caption, startAt, onPicked)
        sheet.show()
    }

    /**
     * Compose 版卡片里的目录选择器（#1136 迁移过渡签名，W10 实现）。
     *
     * 与 [attachTo] 同语义：在已经打开的 [ComposeCodaSheet] 里就地显示目录列表。
     */
    fun attachTo(
        into: com.coda.mobileui.ui.ComposeCodaSheet,
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        // W10：接入 ComposeCodaSheet 的 navigate/content/primaryAction/onDismiss。
    }

    /**
     * 在一张**已经打开**的卡片里就地显示目录选择器。
     *
     * 工作区菜单点"切换工作区目录"走这条路：菜单卡片原地换成选择器，不再关一张开一张。
     */
    fun attachTo(
        into: CodaSheet,
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        into.navigate {
            title(caption)
            content { column ->
                // navigate 之后 content 闭包拿到的是新列，交给 bind 里的渲染逻辑刷新
                // OCR low #503：caption/onPicked 只用于本函数其余部分，bindContent 不再收。
                bindContent(into, activity, startAt, column)
            }
            primaryAction("选择此目录") { confirmAction(into, activity, startAt, onPicked) }
        }
        into.onDismiss { removeDir(into) }
    }

    /**
     * 记录每个宿主当前所在目录：就地换页时目录内导航要能就地刷新。
     *
     * 真正的弱引用键（#502，OCR #821 修正）：表按身份存 WeakReference→目录，
     * 不再直接强引用 CodaSheet。Activity 旋转/finish 不走 dismiss() 时，
     * 宿主被 GC 后条目由 prune 回收；另外挂 OnAttachStateChangeListener，
     * 视图从窗口分离时主动清掉条目，不必等 GC。
     */
    private val currentDir =
        java.util.Collections.synchronizedMap(
            java.util.IdentityHashMap<java.lang.ref.WeakReference<CodaSheet>, File>(),
        )

    private fun dirOf(sheet: CodaSheet): File? {
        synchronized(currentDir) {
            for ((ref, dir) in currentDir) if (ref.get() === sheet) return dir
        }
        return null
    }

    private fun setDir(
        sheet: CodaSheet,
        dir: File,
    ) {
        synchronized(currentDir) {
            val existing = currentDir.keys.firstOrNull { it.get() === sheet }
            currentDir[existing ?: java.lang.ref.WeakReference(sheet)] = dir
        }
    }

    private fun removeDir(sheet: CodaSheet) {
        synchronized(currentDir) {
            currentDir.keys.removeAll { it.get() === sheet || it.get() == null }
        }
    }

    /** 记住目录，并保证视图分离时清理，避免静态表持有已销毁的 Activity。 */
    private fun track(
        sheet: CodaSheet,
        dir: File,
        anchor: View?,
    ) {
        setDir(sheet, dir)
        if (anchor == null) {
            prune()
            return
        }
        // 视图分离时**只回收已死的弱引用**，不删活着的宿主（OCR #960）：
        // CodaSheet.show() 会先移除旧根视图（触发 onViewDetachedFromWindow）再对同一个
        // 实例重新调 contentBlock，就地 navigate 也会重建内容。若分离即 removeDir，
        // 重新显示时会退回 startAt，用户浏览到的目录被清掉。真正的清理由 onDismiss
        // 与确认路径负责；未被显式关闭的宿主由弱引用在 GC 后由 prune 收走。
        anchor.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    prune()
                }
            },
        )
        prune()
    }

    /**
     * 清掉已被回收的宿主条目。
     *
     * 只按「弱引用已空」清（#801）：track 在 contentBlock 里同步执行，
     * 那时 CodaSheet.show 还没把 isShowing 置 true，按 !isShowing 清会把
     * 刚登记的宿主立刻删掉。活着但尚未显示的宿主不能动；
     * 已显示又关闭的宿主由 onDismiss / onViewDetached 主动清。
     */
    private fun prune() {
        synchronized(currentDir) {
            currentDir.keys.removeAll { it.get() == null }
        }
    }

    /**
     * 目标目录是否可用（OCR low #67 的延续 + #958）：只读挂载/受保护目录能打开能浏览，
     * 但 .coda 状态永远存不下。
     *
     * 探测必须**无副作用**：直接复用 [WorkspaceRoots.existsUsable] 的判据
     * （isDirectory + canWrite），不再调 `Workspaces.ensureState`。这个选择器也用于
     * 「跳转到目录」「移动到目录」，确认的目标不一定会成为工作区；在这里 mkdirs 出
     * `.coda`，用户之后放弃回调时就留下一个空状态目录（OCR #958）。真正需要 `.coda`
     * 的工作区切换由 `Workspaces.ensureState` 在确认要走切换流程时执行
     * （WorkspaceActivity.switchRootNow 失败会提示且不落设置）。
     * 只捕获 [Exception]：OOM 等致命错误不该被当成「目录不可用」吞掉（与 Workspaces 约定一致）。
     */
    private fun writable(dir: File): Boolean =
        try {
            WorkspaceRoots.existsUsable(dir)
        } catch (_: Exception) {
            false
        }

    private fun currentDirOf(startAt: File): File = if (startAt.isDirectory) startAt else startAt.parentFile ?: File("/")

    /**
     * 确认动作（attachTo/bind 两个入口共用）：解析目标 → 可写校验 → 回调 → 清理并关闭。
     * 之前两处各抄一份，任何后续调整都得改两遍、容易漏改。
     */
    private fun confirmAction(
        sheet: CodaSheet,
        activity: Activity,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        val target = dirOf(sheet) ?: currentDirOf(startAt)
        // 可写探测仍是磁盘 IO（isDirectory + canWrite），不能挂在点击处理的主线程上
        // （OCR #958）：放到后台，回来再走回调。
        Bg.run {
            val ok = writable(target)
            main.post {
                if (!ok) {
                    Toast.makeText(activity, "该目录不可写，无法作为工作区", Toast.LENGTH_SHORT).show()
                    return@post
                }
                // 回调里抛异常也要保证清理（OCR #959）：否则卡片留在原地、表里还留着
                // 这个宿主的旧目录，下一次打开会从错误的目录开始。
                try {
                    onPicked(target)
                } finally {
                    removeDir(sheet)
                    sheet.dismiss()
                }
            }
        }
    }

    private fun bind(
        sheet: CodaSheet,
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        sheet.title(caption)
        sheet.content { column -> bindContent(sheet, activity, startAt, column) }
        sheet.primaryAction("选择此目录") { confirmAction(sheet, activity, startAt, onPicked) }
        sheet.onDismiss { removeDir(sheet) }
    }

    private fun bindContent(
        sheet: CodaSheet,
        activity: Activity,
        startAt: File,
        column: LinearLayout,
    ) {
        if (dirOf(sheet) == null) track(sheet, currentDirOf(startAt), column)

        // OCR low #506：先赋空 lambda 再覆盖是死代码，直接声明局部渲染函数。
        fun render(col: LinearLayout) {
            // 标题/副标题由 CodaSheet 注入同一列（show/navigate 先加标题再回调
            // contentBlock），整列 removeAllViews 会连 caption 一起抹掉且不会补回。
            // 选择器自己的行单独放一层容器、只清这层；宿主重建整列时容器随之重建。
            val list =
                col.findViewWithTag<LinearLayout>(ROWS_TAG)
                    ?: LinearLayout(activity)
                        .apply {
                            orientation = LinearLayout.VERTICAL
                            tag = ROWS_TAG
                        }.also { col.addView(it) }
            list.removeAllViews()
            val current = dirOf(sheet) ?: currentDirOf(startAt)
            list.addView(pathLabel(activity, current))
            val parent = current.parentFile
            if (parent != null) {
                list.addView(
                    entry(activity, "上一级", true) {
                        setDir(sheet, parent)
                        // 直接就地重画行容器：refreshContent 会整列清空且不回填
                        // 标题/副标题（CodaSheet.kt refreshContent 只 removeAllViews +
                        // 调 contentBlock），caption 会因此丢失。
                        render(col)
                    },
                )
            }
            // 目录列表要读存储（外置存储走 FUSE），目录条目多时单次可达上百毫秒；
            // 原来在点击处理里同步 listFiles，连点会明显卡顿甚至在慢速/受保护存储上 ANR
            // （OCR #992）。这里放到后台线程，只把结果回主线程刷新行容器。
            Bg.run {
                // listFiles() 对「空目录」与「无权限/IO 错误」都返回 null，不能一律当空（#505）。
                // 目录/隐藏名过滤折进同一次遍历，不再为非目录条目物化 File 对象。
                val listed =
                    runCatching {
                        current.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
                    }.getOrNull()
                val children = listed?.sortedBy { it.name.lowercase() }
                main.post {
                    // 用户快速连点两级时，先发的请求可能后回来：目录已经变了就丢弃，
                    // 否则旧结果会盖掉新目录的行。宿主被关掉时行容器已不在，同样直接退出。
                    if (dirOf(sheet) != current) return@post
                    val rows = col.findViewWithTag<LinearLayout>(ROWS_TAG) ?: return@post
                    if (children == null) {
                        rows.addView(entry(activity, "无法读取此目录（权限不足或存储不可用）", false) {})
                        rows.addView(
                            entry(activity, "重试", true) {
                                render(col)
                            },
                        )
                    } else {
                        if (children.isEmpty()) {
                            rows.addView(entry(activity, "此目录下没有子目录", false) {})
                        }
                        for (dir in children) {
                            rows.addView(
                                entry(activity, dir.name, true) {
                                    setDir(sheet, dir)
                                    // 同上：就地重画，caption/副标题保持不动。
                                    render(col)
                                },
                            )
                        }
                    }
                }
            }
        }
        render(column)
    }

    /** 选择器行容器的 tag：render 只清这一层，不动 CodaSheet 注入的标题/副标题。 */
    private const val ROWS_TAG = "dir_picker_rows"

    /** 回主线程刷新行容器用（目录列表在 Bg 线程读）。 */
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dp(
        activity: Activity,
        value: Float,
    ): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun pathLabel(
        activity: Activity,
        path: File,
    ): TextView =
        TextView(activity).apply {
            text = path.absolutePath
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, 0, 0, dp(activity, 8f))
        }

    private fun entry(
        activity: Activity,
        name: String,
        enabled: Boolean,
        click: () -> Unit,
    ): View {
        val row =
            TextView(activity).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER_VERTICAL
                // 触摸目标至少 48dp：原先写死 14px，在 3x 屏上只有 4.7dp（#504）。
                val vert = dp(activity, 14f)
                setPadding(0, vert, 0, vert)
                minimumHeight = dp(activity, 48f)
                alpha = if (enabled) 1f else 0.5f
            }
        if (enabled) row.setOnClickListener { click() }
        return row
    }
}
