package com.coda.mobileui.workspace

import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coda.mobileui.R
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.ArchiveKit
import com.coda.mobileui.core.TarLinkSafety
import com.coda.mobileui.core.TarListing
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文件页：逐级浏览、查看与编辑文本、重命名、移动、删除与新建。
 */
open class FilesPage(
    host: WorkspaceActivity,
    private val saved: JSONObject,
) : WorkspacePage(host) {
    override val kind: String = WorkspaceTabs.FILES
    override val title: String = "文件"

    /**
     * 只装编辑区、不建目录列表。
     *
     * 浏览与编辑是两种页面类型：文件列表是 [FilesPage] 的常态，编辑器由 [EditorPage]
     * 复用同一套编辑实现，但只装编辑区。
     */
    protected open val editorOnly: Boolean = false

    private lateinit var shell: FrameLayout

    /** 双栏容器：左右两栏各是一套完整目录列表，彼此独立。 */
    private lateinit var split: LinearLayout
    private lateinit var rightScroll: ScrollView

    /** 目录列举的代际（#64）：切目录后旧结果不再写入列表。 */
    private var listGeneration = 0

    /** 压缩包列举的代际（#91）：包内切目录或退包后旧结果作废。 */
    private var archiveGeneration = 0
    private lateinit var rightColumn: LinearLayout
    private lateinit var editorBody: View
    private lateinit var markdownPreview: ScrollView
    private lateinit var markdownPreviewText: TextView
    private var markdownMode = false

    /** 当前在活动的那一栏。文件操作作用在这一栏，另一栏作为移动/复制的目标。 */
    private var activeSide = Side.LEFT

    /** 两栏容器与分隔线：单栏时要连容器一起隐藏，只藏分隔线会留下半屏空白。 */
    private var leftSlot: View? = null
    private var rightSlot: View? = null
    private var dividerView: View? = null

    /**
     * 是否启用双栏。
     *
     * 双栏是默认布局（#1005）：之前按 `smallestScreenWidthDp >= 600` 判定，手机永远
     * 落到单栏，用户看到的「双栏不见了」就是这个默认值。手机上切到单栏的选择会随
     * 标签状态保存，下次回来仍是他自己选的布局，不会被默认值覆盖。
     */
    private var dualPane = true

    private enum class Side { LEFT, RIGHT }

    private lateinit var listScroll: ScrollView
    private lateinit var listColumn: LinearLayout
    private lateinit var editor: LinearLayout
    private lateinit var editorInput: EditText
    private lateinit var editorTitle: TextView
    private lateinit var editorStatus: TextView
    private lateinit var editorGutter: android.widget.HorizontalScrollView
    private lateinit var editorGutterText: TextView
    private lateinit var editorGuide: IndentGuideView

    /** 当前编辑文件的词法规则；纯文本时为 null。 */
    private var editorRules: LanguageRules? = null

    /** 高亮重扫的节流令牌：改动后延迟合并，避免每敲一个字都整篇重扫。 */
    private val highlightTick = Runnable { runHighlight() }

    /** 单调编辑计数：TextWatcher 每次改动递增，供高亮缓存判「变过又变回来」。 */
    private var editorEditRevision = 0L

    /** 逻辑总行数缓存（OCR #821）：文本变化时增量维护，光标移动不再全文扫。 */
    private var editorTotalLines = 1

    /** beforeTextChanged 记下的被删段换行数，供增量计数。 */
    private var pendingRemovedNewlines = 0

    private var wrapEnabled = false

    /** 有未保存修改。用于标题上的圆点，对应 VS Code 的脏标记。 */
    private var dirty = false

    /** 这一份文件实际用的缩进单位（制表符或若干空格），供参考线与回车缩进使用。 */
    private var indentUnit = "    "

    /** 加载文件期间关掉输入辅助，否则 setText 也会被自动配对改写。 */
    private var suppressEdits = false

    private var current: File = host.root
    private var editing: File? = null
    private var originalText: String = ""

    /**
     * 这份正文读进来时识别出的编码。
     *
     * 编辑器按 UTF-8 硬读写会把 GBK 文本的汉字替换成 U+FFFD 再写回去，原内容不可逆丢失。
     * 读入时记录编码，保存时按同一编码写回，界面只在非 UTF-8 时额外标出来。
     */
    private var editorCharset: java.nio.charset.Charset = Charsets.UTF_8

    /**
     * 读入时严格解码失败，正文里是 U+FFFD 替换字符（OCR）。
     *
     * 这种正文按任何编码写回都会把替换字符固化到磁盘，原文不可逆丢失；
     * 因此只允许查看，保存入口必须先拦住。
     */
    private var editorLossyDecode = false

    /** 行号槽与缩进参考线的合并刷新：按键后不必立刻整篇重建。 */
    private val chromeTick = Runnable { refreshChromeHeavy() }

    /** 长度没变时的脏比较：合并到一次，避免每个字符都整篇比较。 */
    private val dirtyTick = Runnable { compareDirty() }

    /**
     * 正在浏览的压缩包（null 表示在普通目录里）。
     *
     * 打开压缩包后沿用同一套列表界面：`current` 仍指向压缩包所在的真实目录，
     * 包内位置另记在 [archivePath]。这样"上一级"在包根时会自然回到压缩包所在目录，
     * 不需要为压缩包单独做一套返回栈。
     */
    private var archive: File? = null

    /** 包内当前路径，空串表示压缩包根。 */
    private var archivePath: String = ""

    /**
     * 这个包是怎么被认出来的。
     *
     * 后缀明确是压缩包时为对应类型；后缀不认识但内容像 zip 时记 [ArchiveKit.Kind.ZIP]，
     * 后续列目录/读文件都按它走，不会再因为后缀回落到"不认识"。
     */
    private var archiveKind: ArchiveKit.Kind = ArchiveKit.Kind.UNKNOWN

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun build(): View {
        shell = FrameLayout(host)
        // 编辑器页：只装编辑区，目录列表根本不存在。
        if (editorOnly) {
            shell.addView(buildEditor(), FrameLayout.LayoutParams(MATCH, MATCH))
            editor.visibility = View.VISIBLE
            editor.post { loadFileFromState() }
            return shell
        }
        // 默认双栏（#1005）；用户在菜单里切过单栏就把那个选择记在状态里，
        // 切回来时沿用，不再被默认值顶回去。
        if (saved.has("dualPane")) dualPane = saved.optBoolean("dualPane", true)
        split =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            }
        listScroll = scrolling()
        listColumn = scrollColumn(listScroll)
        split.addView(paneSlot(listScroll, true).also { leftSlot = it })
        dividerView =
            View(host).apply {
                setBackgroundColor(outline)
                layoutParams = LinearLayout.LayoutParams(dp(0.7f), MATCH)
            }
        split.addView(dividerView)
        rightScroll = scrolling()
        rightColumn = scrollColumn(rightScroll)
        split.addView(paneSlot(rightScroll, false).also { rightSlot = it })
        shell.addView(split, FrameLayout.LayoutParams(MATCH, MATCH))
        shell.addView(buildEditor(), FrameLayout.LayoutParams(MATCH, MATCH))
        current = resolveInitial()
        applyDualPane()
        renderList()
        return shell
    }

    /** 编辑器页用：按状态里记录的路径载入文件；文件没了就关掉这个标签。 */
    protected fun loadFileFromState() {
        // 只读预览（压缩包内的文件）正文不从磁盘读，按标签 key 去宿主取。
        if (saved.optBoolean("readonly")) {
            val content = host.editorBuffer(saved.optString("bufferKey"))
            if (content != null) {
                openReadOnlyText(saved.optString("name"), content)
            } else {
                toast("预览内容已失效")
                host.closePage(this)
            }
            return
        }
        val path = saved.optString("path")
        if (path.isEmpty()) {
            // 文件被删除后解除绑定的标签：正文没有持久化，直接说明并关掉。
            if (saved.optBoolean("detached")) {
                toast("文件已被删除")
                host.closePage(this)
            }
            return
        }
        val file = File(path)
        if (!file.isFile) {
            toast("文件已不存在")
            host.closePage(this)
            return
        }
        // 恢复持久化标签同样要守 2MB 上限，否则重启后可能把大文件整份读进内存。
        if (file.length() > MAX_EDIT_BYTES) {
            toast("文件超过 2 MB，未打开")
            host.closePage(this)
            return
        }
        // 文件页刚读过一遍正文：直接用它，别为了同一个文件再读一次。
        val prefetched = host.takePrefetched(path)
        if (prefetched != null) {
            showEditor(file, prefetched.first, saved.optBoolean("markdown"), prefetched.second)
            return
        }
        readInto(
            file,
            onFail = { toast(it) },
            done = { text, charset, lossy -> showEditor(file, text, saved.optBoolean("markdown"), charset, lossy) },
        )
    }

    /** 编辑器页用：显示一段只读文本（压缩包内的文件预览等）。 */
    protected fun showReadOnlyBuffer(
        name: String,
        content: String,
    ) {
        openReadOnlyText(name, content)
    }

    /** 编辑器内容被改动。编辑器页用它把预览标签转成常驻。 */
    protected open fun onEditorContentChanged() {}

    /** 编辑器页用：顶部菜单里的保存。 */
    protected fun saveCurrentFile() = saveEditor()

    /**
     * 已打开的标签切换 Markdown 模式。
     *
     * 「打开方式 → Markdown 编辑器」命中的是已有标签时，只改这个状态，不重建页面：
     * 否则界面毫无变化，看起来像功能失效。
     */
    fun setMarkdownMode(on: Boolean) {
        if (markdownMode == on) return
        markdownMode = on
        if (!on && ::markdownPreview.isInitialized && markdownPreview.visibility == View.VISIBLE) {
            markdownPreview.visibility = View.GONE
            editorBody.visibility = View.VISIBLE
        }
        refreshEditorTitle()
    }

    /**
     * 编辑器持有的文件被改名或移动：把保存目标改到新路径。
     *
     * 不改的话保存会把旧路径的文件重新创建出来，改名后的文件永远收不到修改。
     */
    fun rebindEditorPath(
        oldPath: String,
        newFile: File,
    ) {
        val current = editing ?: return
        if (current.absolutePath != oldPath) return
        editing = newFile
        loadedMtime = runCatching { newFile.lastModified() }.getOrDefault(loadedMtime)
        sizeCachePath = null
        refreshEditorTitle()
        refreshCursorStatus()
        toast("文件已移动到 ${newFile.name}")
    }

    /** 文件已被删除：保留正文，但解除保存目标，避免保存时把文件重新创建出来。 */
    fun detachDeletedFile(path: String) {
        val current = editing ?: return
        if (current.absolutePath != path) return
        // detach 时就把文件名留下：普通编辑器标签的 state 只有 path/markdown，
        // 构造时的 saved 里没有 name；解除绑定后 path 也没了，不记这一笔
        // 标签栏就退回通用的「编辑器」，用户分不清保留的是哪个文件（OCR medium）。
        detachedName = current.name
        editing = null
        // 用独立的 detached 状态而不是 readOnlyPreview（#793）：
        // 后者会强清 dirty 并让 hasUnsavedEditor 失效，未保存编辑被静默丢弃。
        detachedFile = true
        // 解除绑定后状态栏改走只读分支：字节数按当前正文算，并清掉旧路径的大小缓存。
        previewBytes = editorInput.text
            ?.toString()
            ?.toByteArray(editorCharset)
            ?.size
            ?.toLong() ?: 0L
        sizeCachePath = null
        refreshEditorTitle()
        refreshCursorStatus()
        toast("文件已被删除，当前内容不再写回磁盘")
    }

    /** 编辑器页用：顶部菜单里的关闭（会先问未保存的修改）。 */
    protected fun closeCurrentEditor() = closeEditor()

    /** 一栏的容器：占据半屏，点击空白处会把活动栏切过来。 */
    private fun paneSlot(
        scroll: ScrollView,
        isLeft: Boolean,
    ): View =
        FrameLayout(host).apply {
            layoutParams = LinearLayout.LayoutParams(0, MATCH, 1f)
            setOnClickListener { switchSide(if (isLeft) Side.LEFT else Side.RIGHT) }
            addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        }

    private fun switchSide(side: Side) {
        // 单栏时右栏不可见，不能把操作目标切到一个看不见的栏上。
        if (!dualPane) return
        if (side == activeSide) return
        activeSide = side
        applyPaneIndicator()
    }

    /**
     * 活动栏用浅色主题色底标出来：新建、复制、移动的落点由它决定，不能是隐藏状态。
     *
     * 不能用 surfaceContainerLow：卡片本身就是这一档颜色，栏底同色会让活动栏里的
     * 卡片整块消失（双栏成为默认布局后手机上到处可见）。改成压低透明度的主色，
     * 与编辑器当前行底同一套取色。
     */
    private fun applyPaneIndicator() {
        val activeColor = tintAlpha(primary, 0.08f)
        leftSlot?.setBackgroundColor(
            if (dualPane && activeSide == Side.LEFT) activeColor else android.graphics.Color.TRANSPARENT,
        )
        rightSlot?.setBackgroundColor(
            if (dualPane && activeSide == Side.RIGHT) activeColor else android.graphics.Color.TRANSPARENT,
        )
    }

    private fun applyDualPane() {
        if (!::split.isInitialized) return
        // 单栏时把右栏容器与分隔线一起隐藏；只藏分隔线会让右栏继续占半屏。
        val visible = if (dualPane) View.VISIBLE else View.GONE
        rightSlot?.visibility = visible
        dividerView?.visibility = visible
        rightScroll.visibility = visible
        if (!dualPane) activeSide = Side.LEFT
        applyPaneIndicator()
    }

    private fun operationDir(): File = if (dualPane && activeSide == Side.RIGHT) rightDir ?: current else current

    /** 右栏当前路径。双栏开启后，另一栏的位置独立维护，切换目录不动它。 */
    private var rightDir: File? = null

    private fun rightPath(): String = rightDir?.absolutePath ?: current.absolutePath

    /** 右栏目录列举的代际（OCR）：右栏切目录后旧结果作废，不能覆盖新目录。 */
    private var rightListGeneration = 0

    override fun onShown() {
        // 编辑器页没有 listColumn：先判编辑器，否则这个短路会让切回编辑标签永远
        // 不检查磁盘变化。
        if (::editor.isInitialized && editor.visibility == View.VISIBLE) {
            // 从设置页返回时同步代码字号、行号、换行与代码主题。
            applyCodeDisplaySettings()
            refreshEditorIfChangedOnDisk()
            return
        }
        if (!::listColumn.isInitialized) return
        renderList()
        renderRightPane()
    }

    /** 磁盘上的文件比载入时新：干净就静默重载，脏则保留当前内容并提示。 */
    private fun refreshEditorIfChangedOnDisk(force: Boolean = false) {
        val file = editing ?: return
        if (!file.isFile) {
            // mtime 归零会被当成「没有更新」，保存时静默重建文件。这里明确提示。
            toast("文件已被外部删除，继续保存会重新创建它")
            loadedMtime = 0L
            return
        }
        if (file.length() > MAX_EDIT_BYTES) {
            // 外部把文件撑过上限：不能静默 return，否则用户继续编辑陈旧内容，
            // 保存时会用旧缓冲覆盖更大的磁盘文件。按冲突处理，保存前必须确认。
            if (!externalConflict) {
                externalConflict = true
                toast("磁盘上的文件已超过编辑上限，当前内容保留；保存前会再确认")
            }
            return
        }
        val mtime = runCatching { file.lastModified() }.getOrDefault(0L)
        if (!force && mtime <= loadedMtime) return
        if (dirty) {
            // 不推进 loadedMtime：否则这次冲突会被“记住已处理”，保存时直接覆盖外部改动。
            externalConflict = true
            toast("磁盘上的文件已被修改，当前未保存内容保留；保存前会再确认")
            return
        }
        // 等长替换的判脏是去抖的（OCR r10）：读+解码可能超过 200ms 窗口，
        // 先结算在途判脏再决定，否则刚打过的字被当成干净覆盖掉。
        flushDirty()
        if (dirty) {
            externalConflict = true
            toast("磁盘上的文件已被修改，当前未保存内容保留；保存前会再确认")
            return
        }
        val token = ++reloadGeneration
        readInto(
            file,
            onFail = { if (token == reloadGeneration && editing === file) toast(it) },
            done = { text, charset, lossy ->
                // 读在途时用户可能已打字（变脏）、切换文件或关掉编辑器：
                // 迟到的结果直接丢弃，不能覆盖更新的内容。
                // OCR r12：读之前的 flush 只关了那一段窗口——读+解码在途时
                // 的等长编辑可能还在 200ms 去抖里，done 里判 dirty 前必须再结算。
                flushDirty()
                if (token != reloadGeneration || editing !== file || dirty) return@readInto
                originalText = text
                editorCharset = charset
                editorLossyDecode = lossy
                loadedMtime = mtime
                suppressEdits = true
                editorInput.setText(text)
                suppressEdits = false
                runHighlight()
                refreshEditorTitle()
                editorInput.post { refreshEditorChrome() }
                toast(if (lossy) "已重新载入磁盘内容（编码无法识别，保存已禁用）" else "已重新载入磁盘内容")
            },
        )
    }

    override fun onBack(): Boolean {
        if (editor.visibility == View.VISIBLE) {
            closeEditor()
            return true
        }
        // 压缩包内按返回：先回包根，再退出到所在目录，与文件夹逐级返回的手感一致。
        if (archive != null) {
            if (archivePath.isEmpty()) {
                exitArchive()
            } else {
                archivePath = archivePath.trimEnd('/').substringBeforeLast('/', "")
                if (archivePath.isNotEmpty()) archivePath += "/"
                renderList()
            }
            return true
        }
        return false
    }

    override fun subtitle(): String? {
        val pack = archive
        return if (pack == null) {
            current.absolutePath
        } else {
            pack.absolutePath + (if (archivePath.isEmpty()) "" else "/" + archivePath.trimEnd('/'))
        }
    }

    override fun saveState(): JSONObject {
        val state =
            JSONObject()
                .put("path", current.absolutePath)
                .put("rightPath", rightDir?.absolutePath ?: "")
                // 布局选择要记住（#1005）：默认值改成双栏后，用户手动切到单栏
                // 如果不持久化，切标签回来又会变回双栏。
                .put("dualPane", dualPane)
        // 编辑器页持久化的必须是被编辑文件，不是工作区根：否则重启后标签被当成
        // 「文件已不存在」，用户的标签直接消失。
        val editorVisible = ::editor.isInitialized && editor.visibility == View.VISIBLE
        val file = editing
        if (detachedFile) {
            // 文件已被删除但正文还在（#787）：必须把 detached 一起持久化。
            // 否则下一次 persist 会把 path 写成工作区根目录，重启后
            // loadFileFromState 发现「不是文件」就提示文件不存在并关掉标签，
            // 「保留正文并说明删除」的意图完全落空。
            // JSONObject.remove 返回 void，不能接在链式 put 前面。
            state.remove("path")
            state
                .put("detached", true)
                // 优先用 detach 时记下的文件名；saved 里的 name 只在恢复出来的
                // detached 标签上有，普通编辑器标签构造时没有这个键。
                .put("name", detachedName.ifEmpty { saved.optString("name") })
                .put("markdown", markdownMode)
        } else if (file != null && (editorOnly || editorVisible)) {
            state.put("path", file.absolutePath).put("markdown", markdownMode)
        } else if (editorOnly && saved.optBoolean("readonly")) {
            // 只读预览没有磁盘路径，沿用原来的 bufferKey，别把状态覆盖成根目录。
            state
                .put("readonly", true)
                .put("name", saved.optString("name"))
                .put("bufferKey", saved.optString("bufferKey"))
        }
        return state
    }

    override fun menuItems(): List<String> =
        if (::editor.isInitialized && editor.visibility == View.VISIBLE) {
            // 编辑器页不该出现「新建文件」这类与当前内容无关的动作。
            listOf("保存", "关闭编辑器", "刷新")
        } else if (archive != null) {
            // 包内浏览：目录类动作（新建/回到工作区目录）会把内容写到包外的父目录，
            // 必须只给包内动作（OCR）。
            listOf("退出压缩包", "上一级", "刷新")
        } else {
            listOf("回到工作区目录", "上一级", "刷新", "新建文件", "新建文件夹", if (dualPane) "切换为单栏" else "双栏显示")
        }

    override fun onMenuItem(label: String) {
        when (label) {
            "保存" -> {
                saveEditor()
            }

            "退出压缩包" -> {
                // 包内菜单专用：回到压缩包所在的真实目录。
                exitArchive()
            }

            "关闭编辑器" -> {
                closeEditor()
            }

            "回到工作区目录" -> {
                open(host.root)
            }

            "上一级" -> {
                val pack = archive
                if (pack != null) {
                    // 包内「上一级」按包内路径返回：改 current 再重渲染会被包内分支
                    // 直接短路掉，看起来像没反应（OCR）。
                    if (archivePath.isEmpty()) {
                        exitArchive()
                    } else {
                        archivePath = archivePath.trimEnd('/').substringBeforeLast('/', "")
                        if (archivePath.isNotEmpty()) archivePath += "/"
                        renderList()
                    }
                } else {
                    current.parentFile?.let { open(it) }
                }
            }

            "刷新" -> {
                // 编辑器页的「刷新当前标签」不能是空动作：重新读一次磁盘内容。
                if (editor.visibility == View.VISIBLE) {
                    refreshEditorIfChangedOnDisk(force = true)
                } else {
                    renderList()
                    renderRightPane()
                }
            }

            "新建文件" -> {
                newFile()
            }

            "新建文件夹" -> {
                newFolder()
            }

            "双栏显示" -> {
                dualPane = true
                if (rightDir == null) rightDir = current
                applyDualPane()
                renderRightPane()
                renderList()
            }

            "切换为单栏" -> {
                dualPane = false
                activeSide = Side.LEFT
                applyDualPane()
                renderList()
            }
        }
    }

    // -------------------------------------------------------------- 右栏

    private fun renderRightPane() {
        if (!dualPane || !::rightColumn.isInitialized) return
        val dir = rightDir ?: current
        rightColumn.removeAllViews()
        // 与左栏一致：骨架（标题、操作）先立住，列举只替换下方的条目区，
        // 大目录也不会让右栏整块空白。
        rightColumn.addView(groupHeader("右栏"))
        // 与左栏同一套骨架（#1005）：新建动作独立成操作区，「上一级」并入列表首项。
        rightColumn.addView(
            actionArea(
                listOf(
                    Action(R.drawable.ic_file_add, "新建文件") {
                        // newFile 作用在当前目录；双栏时先在右栏选中，再让用户切过去确认。
                        rightDir = dir
                        switchSide(Side.RIGHT)
                        newFile()
                    },
                    Action(R.drawable.ic_file, "复制到右栏") { copyCurrentToRight() },
                ),
            ),
        )
        // 目录列举放后台（OCR）：大目录 listFiles + 排序在主线程会明显卡顿。
        // `rightDir` 可能在列举途中被切换，用独立代际丢弃旧结果。
        val token = ++rightListGeneration
        val loading = hint("正在读取目录…")
        rightColumn.addView(loading)
        host.background(
            work = {
                runCatching {
                    dir
                        .listFiles()
                        ?.map { it to it.isDirectory }
                        ?.sortedWith(compareBy({ !it.second }, { it.first.name.lowercase() }))
                }.getOrNull()
            },
            then = then@{ items ->
                if (token != rightListGeneration || (rightDir ?: current) != dir) return@then
                rightColumn.removeView(loading)
                renderRightEntries(items)
            },
            onError = onError@{
                if (token != rightListGeneration) return@onError
                rightColumn.removeView(loading)
                // 与左栏同理：读取失败也要保留「上一级」，右栏才退得出去。
                renderRightEntries(null)
            },
        )
    }

    /** 右栏条目渲染：只在主线程调用，数据已由后台读好。 */
    private fun renderRightEntries(items: List<Pair<File, Boolean>>?) {
        // 与左栏一致：「上一级」并入「目录」组首项，不再单独占一张卡片（#1005）。
        rightColumn.addView(groupHeader("目录"))
        if (items == null) {
            rightColumn.addViews(cardGroup(listOf(rightParentRow())))
            rightColumn.addView(hint("无法读取此目录"))
            rightColumn.addView(tail())
            return
        }
        val dirs = items.filter { it.second }.map { it.first }
        val docs = items.filterNot { it.second }.map { it.first }
        rightColumn.addViews(cardGroup(listOf(rightParentRow()) + dirs.map { rightEntryRow(it, true) }))
        // 标题自带留白：不再叠 groupSpacing（#1002）。
        rightColumn.addView(groupHeader("文件"))
        if (docs.isEmpty()) {
            rightColumn.addView(hint("此目录下没有文件"))
        } else {
            rightColumn.addViews(cardGroup(docs.map { rightEntryRow(it, false) }))
        }
        rightColumn.addView(tail())
    }

    /** 右栏的「上一级」：并入「目录」组首项，行为只改右栏位置。 */
    private fun rightParentRow(): View {
        val dir = rightDir ?: current
        val parent = dir.parentFile
        return cardRow(
            R.drawable.ic_arrow_up,
            "..",
            parent?.absolutePath ?: "已是设备根目录",
            null,
            minHeightDp = 48,
            click = {
                if (parent == null) {
                    toast("已是设备根目录")
                } else {
                    rightDir = parent
                    renderRightPane()
                }
            },
        )
    }

    private fun rightEntryRow(
        file: File,
        isDir: Boolean,
    ): View =
        cardRow(
            if (isDir) R.drawable.ic_folder else fileIcon(file.name),
            file.name,
            if (isDir) "目录" else readableSize(file.length()),
            null,
            minHeightDp = 48,
            click = {
                if (isDir) {
                    rightDir = file
                    renderRightPane()
                } else {
                    openFileSmart(file)
                }
            },
            longClick = { showActions(file, Side.RIGHT) },
        )

    /** 与聊天页同一套 Markdown 插件：表格/删除线/任务列表在预览里也要生效。 */
    private val markwon by lazy {
        com.coda.mobileui.MarkdownRender
            .create(host)
    }

    /** 压缩包内预览：不可写，保存与关闭都不该走正常文件流程。 */
    private var readOnlyPreview = false

    private var loadedMtime = 0L

    /** 异步重载代际：回调落地前复核，防止迟到的读覆盖新编辑或新文件。 */
    private var reloadGeneration = 0

    /** 磁盘内容在编辑器脏状态下变过：保存前必须再次确认，不能静默覆盖。 */
    private var externalConflict = false

    /**
     * 目标文件已被删除，但正文留在编辑框里（#793）。
     *
     * 不复用 [readOnlyPreview]：那条分支会强清 dirty，关标签时把未保存编辑
     * 当成干净直接丢弃，保存提示还会说「压缩包内文件只读」。
     */
    private var detachedFile = false

    /** detach 时的文件名：持久化与标签栏都靠它，见 [detachDeletedFile]。 */
    private var detachedName = ""

/** 当前选中的文件（用于复制/移动到另一栏）。 */
    private var selectedFile: File? = null

    private fun pickFile(file: File) {
        selectedFile = file
        toast("已选中 ${file.name}，可用右栏的「复制到右栏」")
        // 选中态要在列表里看得见，不能只有一条 toast。
        renderList()
        renderRightPane()
    }

    private fun copyCurrentToRight() {
        val file = selectedFile
        if (file == null) {
            toast("先在文件页选一个文件")
            return
        }
        val target = rightDir ?: current
        copyFileToDir(file, target)
    }

    /** 把一个文件复制到指定目录，然后刷新两栏。 */
    private fun otherPaneDir(): File = if (activeSide == Side.RIGHT) current else rightDir ?: current

    private fun moveToDir(
        file: File,
        dir: File,
    ) {
        val target = File(dir, file.name)
        protectedReason(file)?.let {
            toast(it)
            return
        }
        if (target.exists()) {
            toast("目标目录已有同名条目")
            return
        }
        val srcPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val dirPath = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        if (file.isDirectory && (dirPath == srcPath || dirPath.startsWith("$srcPath/"))) {
            toast("不能把目录移动到它自己内部")
            return
        }
        host.background(
            work = { moveOutcome(file, target) },
            then = { outcome ->
                when (outcome) {
                    "ok" -> {
                        host.onFilesMoved(file.absolutePath, target.absolutePath)
                        rebindBrowsedPaths(file.absolutePath, target)
                        toast("已移动到 ${dir.name}")
                    }

                    "exists" -> {
                        toast("目标目录已有同名条目")
                    }

                    "copied-not-removed" -> {
                        toast("已复制，但原文件删除失败，两处都还在")
                    }

                    else -> {
                        toast("移动失败，已清理未完成的目标")
                    }
                }
                renderList()
                renderRightPane()
            },
            // onError 在主线程：递归删除大半成品树会 ANR（#64）。
            // moveOutcome 内部已在后台清理，这里只提示。
            onError = { toast("移动失败") },
        )
    }

    /**
     * 在后台执行移动，返回结果代号。
     *
     * 三条硬要求（#510）：存在性检查与写入在同一次任务里做，避免检查后被别人占名；
     * 拷贝中途失败要把半成品删掉，否则残树会让下次重试永远被「已存在」挡住；
     * 源删不掉时不能反过来删目标——那会把唯一一份完整数据也丢掉。
     */
    private fun moveOutcome(
        file: File,
        target: File,
    ): String {
        if (target.exists()) return "exists"
        if (file.renameTo(target)) return "ok"
        val copied = copyIntoTarget(file, target)
        if (copied != "ok") return copied
        return if (file.deleteRecursively()) "ok" else "copied-not-removed"
    }

    /**
     * 复制成 [target]，但只在 target 确由本次操作创建时才保留它（OCR）。
     *
     * 直接 `copyRecursively(target, overwrite = false)` 会在目标被别处并发创建时抛异常，
     * 旧实现在 catch 里 `target.deleteRecursively()` 就把别人的数据删了。这里改成
     * 先复制到同目录的唯一临时名，成功后再改名到 target：改名失败说明 target 已被
     * 别处占用，只删自己的临时副本，不碰 target。
     *
     * @return "ok" / "exists"（目标被别处创建）/ "fail"
     */
    private fun copyIntoTarget(
        file: File,
        target: File,
    ): String {
        val parent = target.parentFile ?: return "fail"
        val tmp = File(parent, ".${target.name}.coda-${System.nanoTime()}.tmp")
        val copied =
            try {
                file.copyRecursively(tmp, overwrite = false)
            } catch (t: Throwable) {
                runCatching { tmp.deleteRecursively() }
                return "fail"
            }
        if (!copied) {
            runCatching { tmp.deleteRecursively() }
            return "fail"
        }
        if (!tmp.renameTo(target)) {
            // 目标在复制期间被别处创建/占用：只清理本次的临时副本。
            runCatching { tmp.deleteRecursively() }
            return if (target.exists()) "exists" else "fail"
        }
        return "ok"
    }

    private fun copyFileToDir(
        file: File,
        dir: File,
    ) {
        val target = File(dir, file.name)
        if (file.isDirectory) {
            val srcPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            val dirPath = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (dirPath == srcPath || dirPath.startsWith("$srcPath/")) {
                toast("不能把目录复制到它自己内部")
                return
            }
        }
        if (target.exists()) {
            toast("同名文件已存在")
            return
        }
        host.background(
            work = {
                // 与移动同理：检查放进任务里，失败时清掉半成品（#510）。
                // 复制走临时名 + 改名，失败只删自己的临时副本，不误删并发创建的目标（OCR）。
                if (target.exists()) {
                    "exists"
                } else {
                    copyIntoTarget(file, target)
                }
            },
            then = { outcome ->
                when (outcome) {
                    "ok" -> toast("已复制到 ${dir.name}")
                    "exists" -> toast("同名文件已存在")
                    else -> toast("复制失败，已清理未完成的目标")
                }
                if (outcome == "ok") {
                    renderList()
                    renderRightPane()
                }
            },
            // 同 moveToDir：清理在 work 块内做，主线程回调只提示。
            onError = { toast("复制失败") },
        )
    }

    // -------------------------------------------------------------- 目录浏览

    private fun resolveInitial(): File {
        val path = saved.optString("path")
        val candidate = if (path.isEmpty()) host.root else File(path)
        // 双栏时把右栏位置也恢复回来，回到上次离开时的布局。
        val savedRight = saved.optString("rightPath")
        if (savedRight.isNotEmpty()) {
            val dir = File(savedRight)
            if (dir.isDirectory) rightDir = dir
        }
        return if (candidate.isDirectory) candidate else host.root
    }

    private fun open(dir: File) {
        val target = if (dir.isDirectory) dir else dir.parentFile ?: host.root
        current = target
        renderList()
    }

    /**
     * 重命名/移动/删除命中正在浏览的目录时，把 current / rightDir 重新绑到有效位置（OCR）。
     *
     * 不重绑的话它们仍指向旧路径：列表渲染成空目录，「上一级」也回不到真正的上级。
     * [newFile] 为 null 表示删除，退回仍然存在的父目录；否则落到新路径下对应的子路径。
     */
    private fun rebindBrowsedPaths(
        oldPath: String,
        newFile: File?,
    ) {
        current = rebindPath(current, oldPath, newFile)
        rightDir = rightDir?.let { rebindPath(it, oldPath, newFile) }
    }

    private fun rebindPath(
        path: File,
        oldPath: String,
        newFile: File?,
    ): File {
        val old = runCatching { File(oldPath).canonicalPath }.getOrDefault(oldPath)
        val here = runCatching { path.canonicalPath }.getOrDefault(path.absolutePath)
        if (here != old && !here.startsWith(old.trimEnd('/') + "/")) return path
        val candidate =
            if (newFile != null) {
                val rel = here.removePrefix(old).trimStart('/')
                if (rel.isEmpty()) newFile else File(newFile, rel)
            } else {
                var anc = path.parentFile
                while (anc != null && !anc.exists()) anc = anc.parentFile
                anc ?: host.root
            }
        return if (candidate.isDirectory) candidate else (candidate.parentFile ?: host.root)
    }

    private fun renderList() {
        if (!::listColumn.isInitialized) return
        listColumn.removeAllViews()
        val pack = archive
        if (pack != null) {
            renderArchiveList(pack)
            return
        }
        // 双栏时给左栏一个标题，与右栏的「右栏」对称；单栏不需要。
        if (dualPane) listColumn.addView(groupHeader("左栏"))
        listColumn.addView(pathCard())
        // 新建文件 / 新建文件夹独立成操作区（#1005）：它们原本是卡片行，与目录条目
        // 连成一片，看不出是「对当前目录的动作」而不是「目录里的内容」。
        listColumn.addView(actionArea(newActions()))
        // 「上一级」不再单独占一张醒目的卡片，改成列表首项（见 renderChildren），
        // 与 MT 管理器的「..」同一套做法：要返回时往上翻到第一项。
        // 目录列举放后台（#64）：大目录 listFiles + 排序在主线程会明显卡顿。
        // 捕获本次目录与代际，回来时目录已换就丢弃，避免旧结果覆盖新目录。
        // 逐条的子目录项数、大小、修改时间也在这里一次算好（OCR）：渲染行时
        // 再 stat / 读子目录，会让整屏条目变成成百上千次主线程 IO。
        val dirSnapshot = current
        val token = ++listGeneration
        val loading = hint("正在读取目录…")
        listColumn.addView(loading)
        host.background(
            work = {
                runCatching {
                    dirSnapshot
                        .listFiles()
                        ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                        ?.map { f ->
                            val isDir = runCatching { f.isDirectory }.getOrDefault(false)
                            EntryInfo(
                                file = f,
                                isDir = isDir,
                                isArchive = !isDir && ArchiveKit.isArchive(f),
                                childCount = if (isDir) runCatching { f.list()?.size ?: 0 }.getOrDefault(0) else 0,
                                length = runCatching { f.length() }.getOrDefault(0L),
                                modifiedAt = runCatching { f.lastModified() }.getOrDefault(0L),
                            )
                        }
                }.getOrNull()
            },
            then = then@{ children ->
                if (token != listGeneration || current != dirSnapshot) return@then
                // 只摘掉占位提示，骨架（路径卡、新建入口）保持不动。
                listColumn.removeView(loading)
                renderChildren(children)
            },
            onError = onError@{
                if (token != listGeneration) return@onError
                listColumn.removeView(loading)
                // 读取抛异常时也走同一套渲染：至少保留「上一级」，用户退得出去。
                renderChildren(null)
            },
        )
    }

    /** 目录内容渲染：只在主线程调用，数据已由后台读好。 */
    private fun renderChildren(children: List<EntryInfo>?) {
        // 「上一级」作为列表首项（#1005）：它本质上是「回到上一层目录」，与列表里的
        // 目录条目同一类动作，单独占一张卡片反而成了页面上最抢眼的东西。
        // 收进「目录」组首项后，要返回时往上翻一屏即可，与 MT 管理器的「..」一致。
        // 读不了目录时同样要给这一项：否则用户只能靠菜单才退得出去。
        listColumn.addView(groupHeader("目录"))
        if (children == null) {
            listColumn.addViews(cardGroup(listOf(parentRow())))
            listColumn.addView(hint("无法读取此目录"))
            listColumn.addView(tail())
            return
        }
        val dirs = children.filter { it.isDir }
        val files = children.filterNot { it.isDir }
        listColumn.addViews(cardGroup(listOf(parentRow()) + dirs.map { entryRow(it) }))
        // 标题自带留白：这里不再叠 groupSpacing，避免分组标题上下间距不一致（#1002）。
        listColumn.addView(groupHeader("文件"))
        if (files.isEmpty()) {
            listColumn.addView(hint("此目录下没有文件"))
        } else {
            listColumn.addViews(cardGroup(files.map { entryRow(it) }))
        }
        listColumn.addView(tail())
        // 目录切换是整块内容替换，屏幕上没有任何过渡会像是没响应。
        // 这里让列表落定后轻微淡入：从旧目录到新目录能看出"翻页"了。
        listColumn.alpha = 0f
        listColumn.translationY = dp(8f).toFloat()
        listColumn
            .animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(Motion.PANEL_MS)
            .setInterpolator(Motion.standard)
            .start()
    }

    private fun tail(): View = View(host).apply { minimumHeight = dp(28f) }

    // ------------------------------------------------------------ 压缩包浏览

    /**
     * 压缩包内部列表：与目录页同一套卡片结构，只有顶部信息卡与"上一级"行为不同。
     *
     * 这样点开压缩包之后的交互与文件夹完全一致——进出子目录、点文件看内容、返回上一级，
     * 用户不需要学第二套操作。
     */
    private fun renderArchiveList(pack: File) {
        val kind = archiveKind.takeIf { it != ArchiveKit.Kind.UNKNOWN } ?: ArchiveKit.kindOf(pack)
        // 列包放后台（#91）：ZIP 要遍历条目、TAR 要等 `tar -tf` 子进程，
        // 几万条目的包在主线程足够 ANR，包内按返回也会卡。
        val pathSnapshot = archivePath
        val token = ++archiveGeneration
        val loading = hint("正在读取压缩包…")
        listColumn.addView(loading)
        host.background(
            work = { ArchiveKit.list(pack, pathSnapshot, host.env, kind) },
            then = then@{ entries ->
                if (token != archiveGeneration || archivePath != pathSnapshot) return@then
                listColumn.removeView(loading)
                renderArchiveEntries(pack, kind, entries)
            },
            onError = onError@{
                if (token != archiveGeneration) return@onError
                listColumn.removeView(loading)
                listColumn.addView(hint("读取压缩包失败，可能已损坏或格式不支持"))
                listColumn.addView(tail())
            },
        )
    }

    /** 压缩包内容渲染：只在主线程调用，条目已由后台列好。 */
    private fun renderArchiveEntries(
        pack: File,
        kind: ArchiveKit.Kind,
        entries: List<ArchiveKit.Entry>,
    ) {
        listColumn.addView(
            infoCard(
                R.drawable.ic_file,
                pack.name + if (archivePath.isEmpty()) "" else "/" + archivePath.trimEnd('/'),
                listOf("${kind.label} 压缩包 · ${entries.size} 项 · ${readableSize(pack.length())}"),
            ),
        )
        // 与目录页同一套骨架（#1005）：动作独立成操作区，「上一级」并入列表首项。
        listColumn.addView(actionArea(listOf(Action(R.drawable.ic_folder, "解压到当前目录") { extractHere(pack) })))
        if (entries.isEmpty()) {
            // 「读不了」与「确实是空的」必须分开说：容器没就绪时 tar 分支只能返回空列表，
            // 复用「没有条目」会让用户以为文件损坏或内容丢了。
            val unavailable = ArchiveKit.unavailableReason(pack, host.env, kind)
            val message =
                unavailable
                    ?: if (archivePath.isEmpty()) "这个压缩包里没有条目" else "此目录下没有内容"
            // 空包/读不了时也要留「上一级」：否则列表里没有出口，只能靠菜单退出。
            listColumn.addView(groupHeader("目录"))
            listColumn.addViews(cardGroup(listOf(archiveParentRow())))
            listColumn.addView(hint(message))
            listColumn.addView(tail())
            return
        }
        val dirs = entries.filter { it.isDir }
        val files = entries.filterNot { it.isDir }
        listColumn.addView(groupHeader("目录"))
        listColumn.addViews(cardGroup(listOf(archiveParentRow()) + dirs.map { archiveEntryRow(pack, it) }))
        listColumn.addView(groupHeader("文件"))
        if (files.isEmpty()) {
            listColumn.addView(hint("此目录下没有文件"))
        } else {
            listColumn.addViews(cardGroup(files.map { archiveEntryRow(pack, it) }))
        }
        listColumn.addView(tail())
        listColumn.alpha = 0f
        listColumn.translationY = dp(8f).toFloat()
        listColumn
            .animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(Motion.PANEL_MS)
            .setInterpolator(Motion.standard)
            .start()
    }

    /** 压缩包内的「上一级」：并入「目录」组首项，包根再往上就退出压缩包。 */
    private fun archiveParentRow(): View {
        val atRoot = archivePath.isEmpty()
        val parentLabel =
            if (atRoot) {
                "退出压缩包"
            } else {
                "/" + archivePath.trimEnd('/').substringBeforeLast('/')
            }
        return cardRow(
            R.drawable.ic_arrow_up,
            "..",
            parentLabel,
            null,
            minHeightDp = 48,
            click = {
                if (atRoot) {
                    // 包根再往上就回到压缩包所在的真实目录
                    exitArchive()
                } else {
                    archivePath = archivePath.trimEnd('/').substringBeforeLast('/', "")
                    if (archivePath.isNotEmpty()) archivePath += "/"
                    renderList()
                }
            },
        )
    }

    /** 压缩包内的一行：目录直接进入，文件点了看内容（与目录页点文件的行为一致）。 */
    private fun archiveEntryRow(
        pack: File,
        entry: ArchiveKit.Entry,
    ): View {
        val detail =
            if (entry.isDir) {
                "目录 · ${timeFormat.format(Date(entry.modifiedAt))}"
            } else {
                val ratio =
                    if (entry.compressedSize > 0 && entry.size > 0) {
                        " · 压缩后 ${readableSize(entry.compressedSize)}"
                    } else {
                        ""
                    }
                "${readableSize(entry.size)}$ratio"
            }
        return cardRow(
            if (entry.isDir) R.drawable.ic_folder else fileIcon(entry.name),
            entry.name,
            detail,
            null,
            minHeightDp = 64,
            click = {
                if (entry.isDir) {
                    archivePath = entry.path.trimEnd('/') + "/"
                    renderList()
                } else {
                    openArchiveFile(pack, entry)
                }
            },
        )
    }

    /** 进入一个压缩包：清掉编辑态，切到包内渲染。 */
    private fun enterArchive(
        pack: File,
        kind: ArchiveKit.Kind = ArchiveKit.kindOf(pack),
    ) {
        archive = pack
        archiveKind = kind
        archivePath = ""
        // 作废在途的目录列举（OCR）：旧目录的 listFiles 结果若在打开包之后返回，
        // 会通过 token/current 守卫，把目录行混进刚渲染的包内列表。
        listGeneration++
        renderList()
    }

    /** 退出压缩包浏览，回到它所在的目录。 */
    private fun exitArchive() {
        archive = null
        archivePath = ""
        // 目录分支只递增 listGeneration：不作废包列表代际的话，
        // 在途的压缩包列表回调仍会通过守卫，把包内卡片混进刚渲染的目录列表。
        archiveGeneration++
        renderList()
    }

    /**
     * 读取包内文件的文本并用同一个编辑器展示。
     *
     * 包内条目是只读的：编辑器照常用来阅读与搜索，但"保存"写不回压缩包，
     * 因此打开时把 editing 置空（保存会提示没有可写目标），避免误以为改了原包。
     */
    private fun openArchiveFile(
        pack: File,
        entry: ArchiveKit.Entry,
    ) {
        if (entry.size > MAX_EDIT_BYTES) {
            toast("文件过大，未打开")
            return
        }
        toast("正在读取…")
        host.background(
            work = { ArchiveKit.readText(pack, entry.path, host.env, kind = archiveKind) },
            then = { text ->
                if (text == null) {
                    toast("无法读取，可能是二进制文件或超过上限")
                } else {
                    // 压缩包内预览同样走独立的编辑器页，只读、不绑定可写文件。
                    host.openReadOnlyEditor(entry.name, text)
                }
            },
            onError = { toast("读取失败") },
        )
    }

    /**
     * 以只读方式打开一段文本：复用编辑器的显示与高亮，但不绑定可写文件。
     *
     * 把 [editing] 置空是关键——saveEditor 找不到目标文件就不会真的写盘，
     * 这样在压缩包内"编辑"不会变成一次无提示的失败。
     */
    private fun openReadOnlyText(
        name: String,
        content: String,
    ) {
        // 先把编辑目标清空：编辑器只用于阅读，保存动作没有可写目标，不会误改原包。
        editing = null
        readOnlyPreview = true
        markdownMode = false
        editorCharset = Charsets.UTF_8
        editorLossyDecode = false
        originalText = content
        previewBytes = content.toByteArray(Charsets.UTF_8).size.toLong()
        dirty = false
        editorRules = CodeHighlighter.detect(name)
        indentUnit = if (editorRules == null) "    " else detectIndentUnit(content)
        refreshEditorTitle()
        suppressEdits = true
        editorInput.setText(content)
        editorInput.setSelection(0)
        suppressEdits = false
        editor.visibility = View.VISIBLE
        runHighlight()
        editorInput.post { refreshEditorChrome() }
    }

    /** 把压缩包解到它所在目录下的同名文件夹。 */
    private fun extractHere(pack: File) {
        val target = File(pack.parentFile ?: host.root, pack.nameWithoutExtension)
        if (target.exists()) {
            toast("同名目录已存在：${target.name}")
            return
        }
        toast("正在解压…")
        // 在主线程先取快照：archive / archiveKind 是界面状态，后台直接读有竞态。
        val browsedPack = archive
        val browsedKind = archiveKind
        host.background(
            work = {
                // 复用进入包时已判定的类型（OCR）：后缀不认识、按内容 sniff 成 ZIP 的包，
                // 只用 kindOf 会得到 UNKNOWN 并落到 tar 分支，解 zip 必然失败。
                // 只有正在浏览的就是这个包时才可信 archiveKind；否则退回后缀/内容探测。
                val kind =
                    (if (browsedPack == pack) browsedKind else ArchiveKit.Kind.UNKNOWN)
                        .takeIf { it != ArchiveKit.Kind.UNKNOWN }
                        ?: ArchiveKit.kindOf(pack).takeIf { it != ArchiveKit.Kind.UNKNOWN }
                        ?: if (ArchiveKit.looksLikeZip(pack)) ArchiveKit.Kind.ZIP else ArchiveKit.Kind.UNKNOWN
                if (kind == ArchiveKit.Kind.ZIP) {
                    extractZip(pack, target)
                } else {
                    target.mkdirs()
                    // tar 条目名与链接目标都要预检：绝对路径、.. 或指向目录外的链接
                    // 会把文件写到目标目录之外。ZIP 分支已有同等校验。
                    if (!tarEntriesSafe(pack, target)) {
                        runCatching { target.deleteRecursively() }
                        return@background false
                    }
                    val r =
                        runCatching {
                            host.env.exec(
                                listOf("tar", "-xf", pack.absolutePath, "-C", target.absolutePath),
                                timeoutMs = 300_000L,
                            )
                        }.getOrNull()
                    if (r == null || !r.ok) {
                        // tar 失败/异常：清掉半解压的残树，否则重试永远撞「已存在」。
                        runCatching { target.deleteRecursively() }
                        false
                    } else {
                        true
                    }
                }
            },
            then = { ok ->
                if (ok) {
                    toast("已解压到 ${target.name}")
                    renderList()
                } else {
                    toast("解压失败")
                }
            },
            onError = { toast("解压失败") },
        )
    }

    /** tar 条目预检：拒绝绝对路径、`..` 组件与指向归档外的符号链接。 */
    private fun tarEntriesSafe(
        pack: File,
        target: File,
    ): Boolean {
        val listed = host.env.exec(listOf("tar", "-tf", pack.absolutePath), timeoutMs = 60_000L)
        if (!listed.ok) return false
        // 必须先还原 GNU tar 的 C 风格转义再校验：`../evil` 可以被列成
        // `\056\056/evil`，字面上既没有 `..` 组件也没有前导 `/`，直接判会放行。
        val names =
            listed.output
                .lineSequence()
                .filter { it.isNotBlank() }
                .map { TarListing.unescape(it.removeSuffix("\r")) }
                .toList()
        if (names.any { !TarLinkSafety.memberSafe(it) }) return false
        val detailed = host.env.exec(listOf("tar", "-tvf", pack.absolutePath), timeoutMs = 60_000L)
        // 详细列表拿不到就无从判断链接：必须判不安全（#792）。
        // 旧实现在这里直接跳过整段校验并返回 true，等于 fail-open。
        if (!TarLinkSafety.listingUsable(detailed.ok, detailed.output)) return false
        // 已列举的成员集合：硬链接的目标必须在其中（#792）。
        // 与 symlinks/symlinkTargets 同一套组件规范化：硬链接目标按这套键查成员。
        val known = names.map { n -> n.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/") }.toSet()
        val root = target.absolutePath
        val lines =
            detailed.output
                .lineSequence()
                .filter { it.isNotBlank() }
                .toList()
        // 第一趟：收集全部符号链接成员及其目标。目标路径的中间组件也可能
        // 是链接（OCR high），必须能按目标展开而不是只按字面深度消 `..`。
        val symlinks = HashSet<String>()
        val symlinkTargets = HashMap<String, String>()
        for (line in lines) {
            val first = line.firstOrNull()
            if (first != 'l' && first != 'h') continue
            val link = TarListing.parseLink(line)
            if (link == null) {
                // 是链接行却解析不出（例如名字里含多个 " -> "，无法无歧义切分）：
                // 不能当成普通文件放行。
                AppLog.w("FilesPage", "拒绝无法解析的链接行")
                return false
            }
            if (!link.hardLink) {
                // 键按组件规范化（去 . 与空段）：成员名可以合法含 `a/./s`、`a//s`，
                // 只去尾部斜杠会让解析前缀永远对不上（OCR 复审 high）。
                val key =
                    link.path
                        .split('/')
                        .filter { it.isNotEmpty() && it != "." }
                        .joinToString("/")
                // 同名链接成员出现两次：解压器按顺序逐个物化，中间的成员
                // 会经过**前一个**目标解析，而校验只看最后一个是绕过（OCR medium）。
                // 无法按出现顺序逐段核实，直接拒绝整个归档（fail-closed）。
                if (!symlinks.add(key)) {
                    AppLog.w("FilesPage", "拒绝重复的符号链接成员：$key")
                    return false
                }
                symlinkTargets[key] = link.target
            }
        }
        for (line in lines) {
            val link = TarListing.parseLink(line) ?: continue
            val ok =
                if (link.hardLink) {
                    TarLinkSafety.hardLinkStaysInside(root, link.path, link.target, known, symlinks)
                } else {
                    // 相对目标按链接自身所在目录解析，不是解压根（#792）；
                    // 目标经过其他链接成员时按那条链接的目标展开（OCR high）。
                    TarLinkSafety.linkStaysInside(root, link.path, link.target, symlinks, symlinkTargets)
                }
            if (!ok) {
                AppLog.w("FilesPage", "拒绝越界链接：${link.path} -> ${link.target}")
                return false
            }
        }
        return true
    }

    /**
     * 解 zip。
     *
     * 只按条目名拼接目标路径，并对结果做一次"必须落在目标目录内"的校验：
     * 压缩包里可以写 `../../etc/x` 这种名字，不校验就等于允许写到任意位置。
     */
    private fun extractZip(
        pack: File,
        target: File,
    ): Boolean =
        runCatching {
            java.util.zip.ZipFile(pack).use { zf ->
                val root = target.canonicalFile
                var extracted = 0L
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val out = File(root, e.name).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator) && out.path != root.path) {
                        // 越界条目直接跳过，不中断整个解压
                        continue
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                        continue
                    }
                    out.parentFile?.mkdirs()
                    // 边写边计数（#65）：原来是整条 copyTo 完再看 out.length()，
                    // 单个超大条目可以一口气写满磁盘，上限形同虚设。
                    // 而且超限时只 return@use 跳出当前条目、循环继续，最后仍返回 true，
                    // 界面照样提示「已解压」。现在超限即删半成品、整体判失败。
                    val ok =
                        zf.getInputStream(e).use { input ->
                            out.outputStream().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var over = false
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    extracted += read
                                    if (extracted > MAX_EXTRACT_BYTES) {
                                        over = true
                                        break
                                    }
                                    output.write(buffer, 0, read)
                                }
                                !over
                            }
                        }
                    if (!ok) {
                        // 只删当前条目不够：先前解出的文件全部留在 target，
                        // 重试永远被「同名目录已存在」挡住。整棵半成品一起清。
                        runCatching { target.deleteRecursively() }
                        AppLog.w(TAG, "解压中断：累计超过上限 $MAX_EXTRACT_BYTES 字节")
                        return@use false
                    }
                }
                true
            }
        }.getOrElse {
            // 中途抛异常同样要清残树，与 move/copy 的清理契约一致。
            runCatching { target.deleteRecursively() }
            false
        }

    private fun pathCard(): View {
        // 不在这里同步 list()：目录项数由后台读完后补（#64）。
        return infoCard(
            R.drawable.ic_folder,
            current.name.ifEmpty { current.absolutePath },
            listOf(current.absolutePath),
            click = { DirectoryPicker.show(host, "跳转到目录", current) { open(it) } },
        )
    }

    /** 新建动作：独立操作区的内容，作用在当前活动栏的目录上。 */
    private fun newActions(): List<Action> =
        listOf(
            Action(R.drawable.ic_file_add, "新建文件") { newFile() },
            Action(R.drawable.ic_folder_add, "新建文件夹") { newFolder() },
        )

    /**
     * 列表首项的「上一级」：与目录条目同形，但用「..」表达层级而不是目录名。
     *
     * 不写「上一级」三个字：它在列表里要和真实目录区分开，`..` 是文件管理器的通用
     * 写法，副标题给出父目录路径，长按/读屏也能知道返回的是哪里。
     */
    private fun parentRow(): View {
        val parent = current.parentFile
        return cardRow(
            R.drawable.ic_arrow_up,
            "..",
            parent?.absolutePath ?: "已是设备根目录",
            null,
            minHeightDp = 48,
            click = { parent?.let { open(it) } ?: toast("已是设备根目录") },
        )
    }

    private fun entryRow(info: EntryInfo): View {
        val file = info.file
        val isDir = info.isDir
        val icon =
            when {
                isDir -> R.drawable.ic_folder
                info.isArchive -> R.drawable.ic_archive
                else -> fileIcon(file.name)
            }
        val selected = dualPane && selectedFile == file
        val trailing =
            when {
                selected -> "✓ 已选"
                isDir -> null
                else -> readableSize(info.length)
            }
        val detail =
            if (isDir) {
                "${info.childCount} 项 · ${timeFormat.format(Date(info.modifiedAt))}"
            } else {
                "${readableSize(info.length)} · ${timeFormat.format(Date(info.modifiedAt))}"
            }
        return cardRow(
            icon,
            file.name,
            detail,
            trailing,
            minHeightDp = 48,
            click = {
                when {
                    isDir -> open(file)

                    // 已知压缩包也要尊重用户按后缀设置的默认打开方式。
                    info.isArchive -> openFileSmart(file)

                    // 双栏时先选中，再点一次才打开；避免一碰就跳走，选不中文件。
                    dualPane && selectedFile != file -> pickFile(file)

                    else -> openFileSmart(file)
                }
            },
            longClick = { showActions(file) },
        )
    }

    private fun fileIcon(name: String): Int {
        // OCR low #513：所有分支原本都返回同一图标，看似按类型区分的 when 是死代码。
        // 目前只有一种文件图标，直接返回；将来要区分类型时再在这里加分支。
        return R.drawable.ic_file
    }

    // -------------------------------------------------------------- 文件操作

    private fun showActions(
        file: File,
        side: Side = Side.LEFT,
    ) {
        activeSide = side
        val sheet = sheet().title(file.name).subtitle(file.absolutePath)
        val isDir = file.isDirectory
        sheet.content { column ->
            column.removeAllViews()
            if (!isDir && ArchiveKit.isArchive(file)) {
                // 压缩包：打开（浏览）与解压是两个最常用的动作，放最上面
                column.addView(
                    actionRowInSheet("打开压缩包", R.drawable.ic_folder) {
                        sheet.dismiss()
                        enterArchive(file)
                    },
                )
                column.addView(
                    actionRowInSheet("解压到当前目录", R.drawable.ic_file_add) {
                        sheet.dismiss()
                        extractHere(file)
                    },
                )
            }
            if (!isDir && !ArchiveKit.isArchive(file)) {
                column.addView(
                    actionRowInSheet("打开", R.drawable.ic_file) {
                        sheet.dismiss()
                        openFile(file)
                    },
                )
            }
            if (!isDir) {
                column.addView(
                    actionRowInSheet("打开方式", R.drawable.ic_file) {
                        sheet.dismiss()
                        showOpenWith(file)
                    },
                )
            }
            if (dualPane) {
                column.addView(
                    actionRowInSheet("复制到另一栏", R.drawable.ic_file_add) {
                        sheet.dismiss()
                        copyFileToDir(file, otherPaneDir())
                    },
                )
                column.addView(
                    actionRowInSheet("移动到另一栏", R.drawable.ic_folder) {
                        sheet.dismiss()
                        moveToDir(file, otherPaneDir())
                    },
                )
            }
            column.addView(
                actionRowInSheet("重命名", R.drawable.ic_edit) {
                    sheet.dismiss()
                    rename(file)
                },
            )
            column.addView(
                actionRowInSheet("移动到", R.drawable.ic_folder) {
                    sheet.dismiss()
                    move(file)
                },
            )
            column.addView(
                actionRowInSheet("删除", R.drawable.ic_trash) {
                    sheet.dismiss()
                    confirmDelete(file)
                },
            )
        }
        sheet.show()
    }

    private fun actionRowInSheet(
        text: String,
        iconRes: Int,
        click: () -> Unit,
    ): View {
        val row =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12f), 0, dp(12f))
                isClickable = true
                setOnClickListener { click() }
            }
        row.addView(
            ImageView(host).apply {
                setImageResource(iconRes)
                setColorFilter(onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { rightMargin = dp(14f) }
            },
        )
        row.addView(label(text, 15f, onSurface))
        row.pressFeedback(pressedAlpha = 0.6f)
        return row
    }

    private fun rename(file: File) {
        protectedReason(file)?.let {
            toast(it)
            return
        }
        inputSheet("重命名", file.name) { name ->
            val target = File(file.parentFile, name)
            if (target.exists()) {
                toast("同名条目已存在")
                return@inputSheet
            }
            val ok = runCatching { file.renameTo(target) }.getOrDefault(false)
            if (ok) {
                host.onFilesMoved(file.absolutePath, target.absolutePath)
                // 改名的正是正在浏览的目录（或它的上级）时，重新绑定，避免停在旧路径。
                rebindBrowsedPaths(file.absolutePath, target)
                renderList()
                renderRightPane()
            } else {
                toast("重命名失败")
            }
        }
    }

    private fun move(file: File) {
        protectedReason(file)?.let {
            toast(it)
            return
        }
        val srcCanonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val rootCanonical = runCatching { host.root.canonicalPath }.getOrDefault(host.root.absolutePath)
        // 工作区自身或它的上级被移走，标签、配置与 rootfs 全部失效。
        if (rootCanonical == srcCanonical || rootCanonical.startsWith(srcCanonical + File.separator)) {
            toast("不能移动工作区目录或它的上级目录")
            return
        }
        DirectoryPicker.show(host, "移动到目录", current) { targetDir ->
            val target = File(targetDir, file.name)
            if (target.absolutePath == file.absolutePath) return@show
            // 目录移进自己内部：renameTo 在部分文件系统上会「成功」，
            // 结果是把整个子树搬进自身，目录结构与内容一起坏掉。
            val srcPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            val dirPath = runCatching { targetDir.canonicalPath }.getOrDefault(targetDir.absolutePath)
            if (file.isDirectory && (dirPath == srcPath || dirPath.startsWith(srcPath + "/"))) {
                toast("不能把目录移动到它自己内部")
                return@show
            }
            // 工作区根不能搬走：搬走后标签、配置、当前页面路径全部失效。
            if (srcPath == runCatching { host.root.canonicalPath }.getOrDefault(host.root.absolutePath)) {
                toast("工作区根目录不能移动")
                return@show
            }
            if (target.exists()) {
                toast("目标目录已有同名条目")
                return@show
            }
            val ok = runCatching { file.renameTo(target) }.getOrDefault(false)
            if (ok) {
                host.onFilesMoved(file.absolutePath, target.absolutePath)
                // 被移动的若是正在浏览的目录（或它的上级），把 current / rightDir 绑到新位置。
                rebindBrowsedPaths(file.absolutePath, target)
                renderList()
                renderRightPane()
            } else {
                toast("移动失败")
            }
        }
    }

    private fun confirmDelete(file: File) {
        protectedReason(file)?.let {
            toast(it)
            return
        }
        val sheet = sheet().title("删除").subtitle(file.name)
        sheet.content { column ->
            column.addView(label("删除后无法恢复。", 13f, onSurfaceVariant))
            column.addView(
                label(file.absolutePath, 12f, onSurfaceVariant).apply {
                    setPadding(0, dp(6f), 0, 0)
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    maxLines = 2
                },
            )
        }
        sheet.primaryAction("删除") {
            sheet.dismiss()
            toast("正在删除…")
            // 递归删除可能遍历上万个文件，放主线程会 ANR（#64）。
            host.background(
                work = { runCatching { deleteRecursive(file) }.getOrDefault(false) },
                then = { ok ->
                    if (ok) {
                        host.onFilesDeleted(file.absolutePath)
                        // 删掉的若是正在浏览的目录（或它的上级），退回仍然存在的父目录，
                        // 否则列表会停在已经不存在的路径上。
                        rebindBrowsedPaths(file.absolutePath, null)
                        renderList()
                        renderRightPane()
                    } else {
                        toast("删除失败")
                    }
                },
            )
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    /**
     * 这个目录能不能被删除／移动。
     *
     * 文件页可以一路浏览到设备根，所以「删除当前目录」不是抽象风险：
     * 停在工作区根上按删除，会把整个工作区（含 .coda 里的标签与配置）清空。
     * 这几条挡的是会直接弄坏环境或系统的目标。
     */
    private fun protectedReason(file: File): String? {
        val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val rootPath = runCatching { host.root.canonicalPath }.getOrDefault(host.root.absolutePath)
        // 共享存储上的 /sdcard 是链接，canonical 之后是 /storage/emulated/0；
        // 只按字面量比较会漏掉它，所以两套写法都要在名单里。
        val blockedRoots =
            setOf(
                "/",
                "/sdcard",
                "/mnt",
                "/mnt/sdcard",
                "/storage",
                "/storage/emulated",
                "/storage/emulated/0",
                "/data",
                "/system",
                "/vendor",
                "/product",
                "/apex",
                "/proc",
                "/sys",
                "/dev",
            )
        return when {
            path == rootPath -> {
                "工作区根目录不能删除或移动"
            }

            // 工作区的祖先目录同样不能动：删掉 /sdcard/Coda 会连带删掉工作区与 .coda 配置。
            rootPath.startsWith(path.trimEnd('/') + "/") -> {
                "工作区所在的上级目录不能删除或移动"
            }

            path in blockedRoots -> {
                "系统目录不能删除或移动"
            }

            path.startsWith("/system") || path.startsWith("/data") || path.startsWith("/vendor") -> {
                "系统目录不能删除或移动"
            }

            else -> {
                null
            }
        }
    }

    /** 符号链接本身不能当目录展开，否则删除会顺着链接清掉目标内容。 */
    private fun isSymlink(file: File): Boolean =
        runCatching {
            java.nio.file.Files
                .isSymbolicLink(file.toPath())
        }.getOrDefault(false)

    private fun deleteRecursive(file: File): Boolean {
        if (file.isDirectory && !isSymlink(file)) {
            file.listFiles()?.forEach { deleteRecursive(it) }
        }
        return file.delete()
    }

    private fun newFile() {
        inputSheet("新建文件", "untitled.txt") { name ->
            val target = File(operationDir(), name)
            if (target.exists()) {
                toast("同名条目已存在")
                return@inputSheet
            }
            val ok =
                runCatching {
                    target.parentFile?.mkdirs()
                    target.createNewFile()
                }.getOrDefault(false)
            if (ok) {
                renderList()
                renderRightPane()
                openFile(target)
            } else {
                toast("创建失败")
            }
        }
    }

    private fun newFolder() {
        inputSheet("新建文件夹", "new-folder") { name ->
            val target = File(operationDir(), name)
            // OCR low #515：同名已存在与无权限会落到同一条「创建失败」，先分辨出来。
            if (target.exists()) {
                toast("同名条目已存在")
                return@inputSheet
            }
            val ok = target.mkdirs()
            if (ok) {
                renderList()
                renderRightPane()
            } else {
                toast("创建失败（可能没有写入权限）")
            }
        }
    }

    /**
     * 条目名校验。
     *
     * 只靠 File(parent, name) 拼路径是不够的：名字里带 `/` 时它会当成
     * 子目录，`..` 能直接跳到父级，结果是「在 A 目录新建、实际写进 B 目录」。
     * 重命名同理，所以统一在这里挡掉。
     */
    private fun invalidNameReason(name: String): String? =
        when {
            name.isBlank() -> "名称不能为空"
            name == "." || name == ".." -> "名称不能是 . 或 .."
            name.contains('/') || name.contains('\u0000') -> "名称不能包含 / 等路径字符"
            else -> null
        }

    private fun inputSheet(
        caption: String,
        initial: String,
        onDone: (String) -> Unit,
    ) {
        val sheet = sheet().title(caption)
        val input =
            EditText(host).apply {
                setText(initial)
                setSelection(text.length)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setSingleLine()
                setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
                background =
                    androidx.core.content.ContextCompat
                        .getDrawable(host, R.drawable.bg_tool_card)
            }
        sheet.content { column ->
            column.removeAllViews()
            column.addView(input)
        }
        sheet.primaryAction("确定") {
            val name = input.text.toString().trim()
            val bad = invalidNameReason(name)
            if (bad != null) {
                toast(bad)
                return@primaryAction
            }
            sheet.dismiss()
            onDone(name)
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    // -------------------------------------------------------------- 文本编辑

    private fun buildEditor(): View {
        // 外观页的代码显示设置之前只写不读：字号、行号、换行在这里真正生效。
        val codeStore =
            com.coda.mobileui.SettingsStore
                .get(host)
        wrapEnabled = codeStore.wrapLongLines
        val codeSizeSp =
            SettingsStore.CODE_FONT_SIZES[
                codeStore.codeFontSizeIndex.coerceIn(SettingsStore.CODE_FONT_SIZES.indices),
            ]
        editor =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(surface)
                visibility = View.GONE
            }
        val header =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8f), dp(12f), dp(12f), dp(8f))
            }
        header.addView(
            ImageView(host).apply {
                setImageResource(R.drawable.ic_arrow_back)
                setColorFilter(onSurface)
                val size = dp(36f)
                layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(6f) }
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                background =
                    androidx.core.content.ContextCompat
                        .getDrawable(host, R.drawable.bg_pill)
                setOnClickListener { closeEditor() }
            },
        )
        editorTitle =
            label("", 15f, onSurface).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            }
        header.addView(editorTitle)
        header.addView(editorChip("预览") { toggleMarkdownPreview() })
        header.addView(editorChip("转到行") { gotoLine() })
        header.addView(editorChip("换行") { toggleWrap() })
        val save =
            label("保存", 14f, primary).apply {
                setTextColor(primary)
                setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                background =
                    androidx.core.content.ContextCompat
                        .getDrawable(host, R.drawable.bg_pill)
                isClickable = true
                setOnClickListener { saveEditor() }
            }
        header.addView(save)
        editor.addView(header)

        // 编辑区：行号槽 + 文本。行号槽放在一个横向滚动的容器里，不随正文横向滚动，
        // 这样横向拖正文时行号始终可见。
        val body =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            }
        editorGutter =
            android.widget.HorizontalScrollView(host).apply {
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(surface)
                // 行号显示由外观页控制：关掉时整条槽一起隐藏，不留下空白边。
                visibility = if (codeStore.showLineNumbers) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(WRAP, MATCH)
            }
        editorGutterText =
            TextView(host).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, codeSizeSp)
                setTextColor(onSurfaceVariant)
                setPadding(dp(12f), dp(6f), dp(10f), dp(14f))
            }
        editorGutter.addView(
            editorGutterText,
            android.widget.FrameLayout.LayoutParams(WRAP, MATCH),
        )
        body.addView(editorGutter)

        // 输入区与缩进指引用 FrameLayout 叠放：指引是纯视觉浮层（View 默认不消费
        // 触摸，事件穿透到下层 EditText）。旧结构把指引作为横向 LinearLayout 的
        // 子 View 且宽 MATCH，把输入框挤成 0 宽——不能点、不能输入、不能滚动，
        // 指引自己还从左到右画满整屏竖线，空文件里尤为刺眼。
        editorGuide =
            IndentGuideView(host).apply {
                guideColor = tintAlpha(color(com.google.android.material.R.attr.colorOnSurfaceVariant), 0.18f)
            }
        val editorCanvas = android.widget.FrameLayout(host)
        editorInput =
            EditorInput(host).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, codeSizeSp)
                setTextColor(onSurface)
                setBackgroundColor(0x00000000)
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setPadding(dp(6f), dp(6f), dp(14f), dp(14f))
                isVerticalScrollBarEnabled = true
                // 与 wrapEnabled 的初始值（自动换行关）保持一致：默认长行横向滚动，
                // 否则界面说「已关闭换行」但实际仍是折行。
                setHorizontallyScrolling(!wrapEnabled)
                layoutParams = android.widget.FrameLayout.LayoutParams(MATCH, MATCH)
                onCaretLine = { refreshEditorChrome() }
                setOnKeyListener { view, code, event -> handleEditorKey(view, code, event) }
                addTextChangedListener(
                    object : android.text.TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            st: Int,
                            c: Int,
                            a: Int,
                        ) {
                            // 记下被删段的换行数（OCR r10）：onTextChanged 只数
                            // 新增段，总行数增量维护，不再每键 O(n) 全文扫。
                            pendingRemovedNewlines =
                                if (s != null && c > 0) {
                                    var n = 0
                                    val end = (st + c).coerceAtMost(s.length)
                                    for (k in st until end) if (s[k] == '\n') n++
                                    n
                                } else {
                                    0
                                }
                        }

                        override fun onTextChanged(
                            s: CharSequence?,
                            st: Int,
                            b: Int,
                            c: Int,
                        ) {
                            // 改动后立刻重画脏标记、行号与光标位置，高亮交给节流令牌合并。
                            // 单调编辑计数：节流窗口内 A→B→A 内容指纹不变，
                            // 但 replace 已丢替换区内的 span，靠计数才能判出要重建。
                            editorEditRevision++
                            // 增量维护总行数（OCR r10）：只数新增段，减去
                            // beforeTextChanged 记下的被删段，按键不再 O(n)。
                            var added = 0
                            if (s != null && c > 0) {
                                val end = (st + c).coerceAtMost(s.length)
                                for (k in st until end) if (s[k] == '\n') added++
                            }
                            editorTotalLines = (editorTotalLines + added - pendingRemovedNewlines).coerceAtLeast(1)
                            refreshDirty()
                            refreshEditorChrome()
                            host.scheduleHighlight(highlightTick)
                            // 程序化载入（setText）不算改动，只有用户真的敲了字才转预览为常驻。
                            if (!suppressEdits) onEditorContentChanged()
                        }

                        override fun afterTextChanged(s: android.text.Editable?) = Unit
                    },
                )
                setOnScrollChangeListener { _, _, _, _, _ ->
                    editorGutter.scrollTo(0, 0)
                    // 行号槽是独立 View，不跟正文一起滚：按 scrollY 整体上移，
                    // 否则长文件滚到中段后行号仍停在第一行。
                    editorGutterText.translationY = -editorInput.scrollY.toFloat()
                }
            }
        editorCanvas.addView(editorInput)
        editorCanvas.addView(
            editorGuide,
            android.widget.FrameLayout.LayoutParams(MATCH, MATCH),
        )
        body.addView(editorCanvas, LinearLayout.LayoutParams(0, MATCH, 1f))
        editorBody = body
        editor.addView(editorBody)

        markdownPreviewText =
            TextView(host).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(onSurface)
                setPadding(dp(16f), dp(16f), dp(16f), dp(24f))
                setTextIsSelectable(true)
            }
        markdownPreview =
            ScrollView(host).apply {
                visibility = View.GONE
                setBackgroundColor(surface)
                addView(markdownPreviewText, ViewGroup.LayoutParams(MATCH, WRAP))
            }
        editor.addView(markdownPreview, LinearLayout.LayoutParams(MATCH, 0, 1f))

        editorStatus =
            label("", 12f, onSurfaceVariant).apply {
                setPadding(dp(16f), dp(6f), dp(16f), dp(12f))
            }
        editor.addView(editorStatus)
        return editor
    }

    private fun isMarkdownFile(file: File): Boolean = file.extension.lowercase() in setOf("md", "markdown", "mdown", "mkd")

    private fun toggleMarkdownPreview() {
        if (!markdownMode) {
            toast("请先用 Markdown 编辑器打开")
            return
        }
        val preview = markdownPreview.visibility != View.VISIBLE
        if (preview) {
            markwon.setMarkdown(markdownPreviewText, editorInput.text.toString())
        }
        markdownPreview.visibility = if (preview) View.VISIBLE else View.GONE
        editorBody.visibility = if (preview) View.GONE else View.VISIBLE
    }

    /**
     * 编辑器本体：只管当前行的位置。
     *
     * 光标移动、点击落点、选区变化最后都会走到 onSelectionChanged，这里记下插入点所在行，
     * 交给外面重画左侧行号与当前行底，避免每处输入路径各自提示一次。
     */
    private class EditorInput(
        context: android.content.Context,
    ) : androidx.appcompat.widget.AppCompatEditText(context) {
        var onCaretLine: (() -> Unit)? = null

        override fun onSelectionChanged(
            selStart: Int,
            selEnd: Int,
        ) {
            super.onSelectionChanged(selStart, selEnd)
            onCaretLine?.invoke()
        }
    }

/**
     * 缩进参考线：按制表宽度画竖线，让深层嵌套与 VS Code 一样有"对齐感"。
     *
     * 只画到内容的最大缩进级别：旧版 while(x < width) 会把竖线画满整个视图宽，
     * 空文件也一整屏，越看越像渲染事故。级别由外面按文本统计后塞进来，<=0 不画。
     */
    private class IndentGuideView(
        context: android.content.Context,
    ) : View(context) {
        /** 每级的像素宽度；<=0 表示这一帧还没量到字宽，直接不画。 */
        var stepPx: Float = 0f

        /** 画几级竖线；0 表示内容无缩进，一条也不画。 */
        var levels: Int = 0

        /** 正文左内边距：竖线要和正文同一个起点，否则整体偏左。 */
        var offsetPx: Float = 0f
        var guideColor: Int = android.graphics.Color.GRAY

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            if (stepPx <= 0f || levels <= 0) return
            val paint =
                android.graphics.Paint().apply {
                    color = guideColor
                    strokeWidth = 1f
                }
            var level = 0
            var x = offsetPx + stepPx
            while (level < levels && x < width) {
                canvas.drawLine(x, 0f, x, height.toFloat(), paint)
                level++
                x += stepPx
            }
        }
    }

    /**
     * 当前行底色：从行首铺到行尾的半透明色块，随主题。
     *
     * 用 LineBackgroundSpan 而不是 BackgroundColorSpan：后者对空行、行尾空白都画不出宽度，
     * 空行时光标所在行没有底色。LineBackgroundSpan 按行绘制整行矩形，颜色由调用方给。
     */
    private class CurrentLineSpan(
        private val color: Int,
    ) : android.text.style.LineBackgroundSpan {
        override fun drawBackground(
            canvas: android.graphics.Canvas,
            paint: android.graphics.Paint,
            left: Int,
            right: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            lineNumber: Int,
        ) {
            // paint 是接下来画正文用的 TextPaint：改完必须还原，
            // 否则半透明底色与 FILL 会泄漏进后续文字绘制。
            val oldColor = paint.color
            val oldStyle = paint.style
            paint.color = color
            paint.style = android.graphics.Paint.Style.FILL
            canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
            paint.color = oldColor
            paint.style = oldStyle
        }
    }

    // ---- 行号槽：结构（编号串）与光标高亮分离缓存（OCR #821）----
    // 原来每次刷新都全文扫描 + 每条视觉行分配 ForegroundColorSpan 重建整串，
    // 光标移动也要付 O(n)。现在结构只在文本/宽度变化时重建；
    // 光标移动只换 active span；滚动只平移 translationY，不重建。
    private var gutterStructureKey = ""
    private var gutterNumbers = IntArray(0)

    /** 每条视觉行编号在串内的 [start,end)：结构重建时一次算好，光标移动 O(1) 取。 */
    private var gutterLineOffsets = IntArray(0)
    private var gutterActiveLine = -1
    private var gutterActiveSpans = emptyList<Any>()

    /** 行号槽的一行：当前行用主题色加粗，其余用弱化色。 */
    private fun gutterMarkup(): android.text.SpannableString {
        val text = editorInput.text ?: android.text.SpannableString("")
        val layout = editorInput.layout
        val visualCount = editorInput.lineCount.coerceAtLeast(1)
        // 结构键：编辑计数 + 视觉行数 + 宽度。换行开关/字号变化会改变
        // 视觉行数或宽度，同样触发重建；纯光标移动不会。
        val key = "$editorEditRevision:$visualCount:${editorInput.width}"
        if (key != gutterStructureKey) {
            // 自动换行后一条逻辑行会拆成多条视觉行：续行留空号，
            // 否则同一逻辑行会出现好几个编号，与「转到行」和状态栏的口径对不上。
            val numbers = IntArray(visualCount)
            var logical = 0
            var scanned = 0
            for (i in 0 until visualCount) {
                val start =
                    if (layout != null) {
                        runCatching { layout.getLineStart(i) }.getOrDefault(scanned)
                    } else {
                        scanned
                    }
                var startsLogical = i == 0
                while (scanned < start && scanned < text.length) {
                    if (text[scanned] == '\n') startsLogical = true
                    scanned++
                }
                if (startsLogical) logical++
                numbers[i] = if (startsLogical) logical else -1
            }
            val builder = StringBuilder()
            for (i in 0 until visualCount) {
                val n = numbers[i]
                if (n > 0) builder.append(n) else builder.append(' ')
                if (i < visualCount - 1) builder.append('\n')
            }
            val markup = android.text.SpannableString(builder.toString())
            // 非当前行统一一个弱化色 span：不再每行分配一个对象。
            if (builder.isNotEmpty()) {
                markup.setSpan(
                    android.text.style.ForegroundColorSpan(onSurfaceVariant),
                    0,
                    builder.length,
                    android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE,
                )
            }
            // 逐行偏移一次算好（OCR r10）：光标移动不再走到光标行为止的
            // 全部行、也不再为每行分配 n.toString()。
            val offsets = IntArray(visualCount * 2)
            var off = 0
            for (i in 0 until visualCount) {
                val n = numbers[i]
                val len = if (n > 0) n.toString().length else 1
                offsets[i * 2] = off
                offsets[i * 2 + 1] = off + len
                off += len + 1
            }
            gutterLineOffsets = offsets
            gutterNumbers = numbers
            gutterActiveLine = -1
            gutterActiveSpans = emptyList()
            // 必须按 SPANNABLE 缓冲存（OCR r10 critical）：默认 NORMAL 会把
            // SpannableString 拷成 SpannedString，后面的强转直接 ClassCastException。
            editorGutterText.setText(markup, android.widget.TextView.BufferType.SPANNABLE)
            gutterStructureKey = key
        }
        updateGutterActive()
        return editorGutterText.text as android.text.SpannableString
    }

    /** 光标行变化时只摘旧 active span、贴新的，O(1)。 */
    private fun updateGutterActive() {
        val markup = editorGutterText.text as? android.text.SpannableString ?: return
        val current = caretLine()
        if (current == gutterActiveLine) return
        for (s in gutterActiveSpans) markup.removeSpan(s)
        gutterActiveSpans = emptyList()
        gutterActiveLine = current
        val numbers = gutterNumbers
        val offsets = gutterLineOffsets
        for (i in numbers.indices) {
            if (numbers[i] == current) {
                val offset = offsets[i * 2]
                val end = offsets[i * 2 + 1]
                val color = android.text.style.ForegroundColorSpan(primary)
                val bold = android.text.style.StyleSpan(Typeface.BOLD)
                markup.setSpan(color, offset, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                markup.setSpan(bold, offset, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                gutterActiveSpans = listOf(color, bold)
                return
            }
        }
    }

    // 行首偏移索引：只在文本变化时重建（一次 O(n)），光标移动二分 O(log n)。
    private var caretIndexRevision = -1L
    private var caretLineStarts = IntArray(0)

    /** 插入点所在的逻辑行（1 起），按换行符数，与「转到行」一致。 */
    private fun caretLine(): Int {
        val text = editorInput.text ?: return 1
        val offset = editorInput.selectionStart.coerceIn(0, text.length)
        if (caretIndexRevision != editorEditRevision) {
            // 两趟原始数组（OCR r10）：ArrayList<Int> 会把每个换行位置装箱，
            // 短行大文件是几十万个 Integer 外加一次数组复制。
            var count = 1
            for (i in 0 until text.length) if (text[i] == '\n') count++
            val starts = IntArray(count)
            starts[0] = 0
            var k = 1
            for (i in 0 until text.length) {
                if (text[i] == '\n') {
                    starts[k] = i + 1
                    k++
                }
            }
            caretLineStarts = starts
            caretIndexRevision = editorEditRevision
        }
        var lo = 0
        var hi = caretLineStarts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (caretLineStarts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo + 1
    }

    /** 文本的逻辑行数（按 `\n` 数），与自动换行无关。 */
    private fun logicalLineCount(text: CharSequence): Int {
        var lines = 1
        for (ch in text) if (ch == '\n') lines++
        return lines
    }

    /** 当前行底色：铺满插入点所在那一整个显示行。 */
    private fun refreshCurrentLine() {
        val text = editorInput.text ?: return
        for (marker in text.getSpans(0, text.length, CurrentLineSpan::class.java)) {
            text.removeSpan(marker)
        }
        // 空文本没有行底可画。这里必须显式短路：setText("") 触发的 selection 回调
        // 赶在 layout 重建之前到达，此时 layout 还是旧文本的，getLineVisibleEnd 会
        // 拿旧行界来对新空文本 setSpan(0, 1)——IndexOutOfBoundsException 的根源。
        if (text.isEmpty()) return
        val length = text.length
        // 光标停在末尾的空行上（OCR low #828）：此时 start == length，任何向前扩一格的
        // span 都会盖住上一行的换行符，把底色画到上一行去。这帧直接跳过。
        if (length > 0 && text[length - 1] == '\n' && editorInput.selectionStart >= length) return
        val layout = editorInput.layout ?: return
        val offset = editorInput.selectionStart.coerceIn(0, length)
        val line = runCatching { layout.getLineForOffset(offset) }.getOrDefault(0)
        // 行界来自 layout，而 layout 在文本刚变、重新测量前是旧值：两边都夹紧到
        // 当前文本长度，宁可这帧画短，也不能越界崩溃。
        val start = layout.getLineStart(line).coerceIn(0, length)
        val rawEnd = layout.getLineVisibleEnd(line).coerceAtLeast(start).coerceIn(0, length)
        // 空行时可见末尾等于行首：扩一个字符，让 LineBackgroundSpan 仍能落在这一行上。
        val end = if (rawEnd > start) rawEnd else (start + 1).coerceAtMost(length)
        if (end <= start && length == 0) return
        text.setSpan(
            CurrentLineSpan(currentLineTint),
            if (end > start) start else (start - 1).coerceAtLeast(0),
            if (end > start) end else start,
            android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE,
        )
    }

    /** 当前行底的取色：主题色压低透明度，深浅模式都成立。 */
    private val currentLineTint: Int
        get() = tintAlpha(color(androidx.appcompat.R.attr.colorPrimary), 0.10f)

    private fun tintAlpha(
        color: Int,
        alpha: Float,
    ): Int {
        val a = (255 * alpha).toInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    /** 光标随时可能动：当前行底与底部状态立刻更新，行号槽合并到一次刷新。 */
    private fun refreshEditorChrome() {
        if (!::editorGutterText.isInitialized) return
        if (editor.visibility != View.VISIBLE) return
        refreshCurrentLine()
        refreshCursorStatus()
        // 行号槽要按视觉行重建整串 span，缩进参考线要遍历全文：按键时先不重建，
        // 合并到一次延迟刷新，避免每个字符都做一遍全量扫描。
        editorInput.removeCallbacks(chromeTick)
        editorInput.postDelayed(chromeTick, 60L)
    }

    /** 行号与缩进参考线的重建：延迟合并后执行。 */
    private fun refreshChromeHeavy() {
        if (!::editorGutterText.isInitialized) return
        if (editor.visibility != View.VISIBLE) return
        // gutterMarkup 内部已按 SPANNABLE 写入并贴好 active span；
        // 这里不能再赋值一遍（默认 setText 会拷成 SpannedString 丢可变性）。
        gutterMarkup()
        editorGutterText.translationY = -editorInput.scrollY.toFloat()
        refreshIndentGuides()
    }

    /** 缩进参考线的步长取等宽字宽；纯文本文件不画。 */
    private fun refreshIndentGuides() {
        if (!::editorGuide.isInitialized) return
        if (editorRules == null) {
            editorGuide.visibility = View.GONE
            return
        }
        editorGuide.visibility = View.VISIBLE
        val paint = editorInput.paint
        editorGuide.stepPx = paint.measureText(indentUnit)
        // 竖线从正文的左内边距起算，否则每条线都比对应缩进偏左一个 padding。
        editorGuide.offsetPx = editorInput.paddingLeft.toFloat()
        // 级别 = 文本里最深一层缩进占几个缩进单位，按真实内容来画，
        // 空文件、顶格写的内容都是 0 条线。
        editorGuide.levels = maxIndentLevels(editorInput.text?.toString() ?: "", indentUnit)
        editorGuide.invalidate()
    }

    /** 文本内最深一层的缩进级数；缩进单位长度非法时恒为 0。 */
    private fun maxIndentLevels(
        text: String,
        unit: String,
    ): Int {
        if (unit.isEmpty()) return 0
        var max = 0
        for (line in text.lineSequence()) {
            var spaces = 0
            for (ch in line) {
                when {
                    ch == ' ' -> spaces++
                    ch == '\t' -> spaces += 4
                    else -> break
                }
            }
            if (line.isBlank()) continue
            val level = spaces / unit.length
            if (level > max) max = level
        }
        return max
    }

    // -------------------------------------------------------------- 编辑增强

    /** 标题上的脏标记：与 VS Code 的未保存圆点同一语义，未改动则撤下。 */
    private fun refreshDirty() {
        if (suppressEdits) return
        if (readOnlyPreview) {
            // 压缩包内预览不可写：内容变化不进脏状态，关闭时不提示。
            dirty = false
            return
        }
        // detached（文件被删）仍要跟踪脏标记（#793）：正文还在编辑框里。
        if (editing == null && !detachedFile) return
        val text = editorInput.text ?: return
        // 长度一变就能断定有改动：不必每个字符都把整篇复制出来比较。
        if (text.length != originalText.length) {
            if (!dirty) {
                dirty = true
                refreshEditorTitle()
            }
            return
        }
        // 长度相同（替换字符、撤销回原文）才需要逐字比较，合并到一次延迟检查。
        editorInput.removeCallbacks(dirtyTick)
        editorInput.postDelayed(dirtyTick, 200L)
    }

    /** 长度没变时的完整比较：替换单个字符、撤销回原文都靠它判定。 */
    private fun compareDirty() {
        if (suppressEdits) return
        if (readOnlyPreview) return
        if (editing == null && !detachedFile) return
        val changed = editorInput.text.toString() != originalText
        if (changed == dirty) return
        dirty = changed
        refreshEditorTitle()
    }

    /** 标题由文件名、Markdown、只读与脏点共同决定，避免几处赋值互相覆盖。 */
    private fun refreshEditorTitle() {
        val name = editing?.name ?: saved.optString("name").ifEmpty { "预览" }
        val parts = mutableListOf(name)
        if (markdownMode) parts += "Markdown"
        if (readOnlyPreview) parts += "只读"
        // 非 UTF-8 显式标出来：保存会按这个编码写回，用户需要能看见。
        if (editorCharset != Charsets.UTF_8) parts += editorCharset.name()
        // 有损解码：正文含替换字符、保存已被禁用，标题上持续标出来。
        if (editorLossyDecode) parts += "编码不可识别"
        val base = parts.joinToString(" · ")
        editorTitle.text = if (dirty) "$base •" else base
    }

    /**
     * 缩进单位推断：与 VS Code 同一启发式——先看有没有制表符，再看最小空格缩进，
     * 缩进看起来是几的倍数就用几个空格。
     */
    private fun detectIndentUnit(text: String): String {
        val lines = text.split('\n').take(2000)
        var tab = false
        var minSpaces = Int.MAX_VALUE
        for (line in lines) {
            if (line.isEmpty()) continue
            var i = 0
            while (i < line.length && (line[i] == ' ' || line[i] == '\t')) {
                if (line[i] == '\t') tab = true
                i++
            }
            if (line.startsWith("  ") && line[0] == ' ') minSpaces = minOf(minSpaces, i)
        }
        if (tab && minSpaces == Int.MAX_VALUE) return "\t"
        if (minSpaces == Int.MAX_VALUE) return "    "
        return if (minSpaces % 4 == 0) "    " else "  "
    }

    /**
     * 编辑器按键辅助，对齐 VS Code 的两条默认行为：
     * 输入左括号/引号时补上右边并让光标停在中间；回车时沿用当前行缩进，行尾是
     * 开括号或冒号时再进一级。只在这两种情形返回 true，其余按键交回输入法。
     */
    private fun handleEditorKey(
        view: android.view.View,
        code: Int,
        event: android.view.KeyEvent,
    ): Boolean {
        if (event.action != android.view.KeyEvent.ACTION_DOWN) return false
        if (suppressEdits || editing == null) return false
        val text = editorInput.text ?: return false
        val start = editorInput.selectionStart
        val end = editorInput.selectionEnd
        if (start < 0 || start != end) return false

        if (code == android.view.KeyEvent.KEYCODE_ENTER) {
            val enterAction = insertSmartNewline(text, start)
            if (enterAction) {
                editorInput.setSelection(start + 1 + enterActionExtra)
                return true
            }
            return false
        }

        val typed = event.unicodeChar.toChar()
        val close = closerFor(typed)
        if (close != null) {
            // 右边已经是同一个右括号：不补新的，光标直接跳过。
            if (start < text.length && text[start] == close) {
                editorInput.setSelection(start + 1)
                return true
            }
            text.insert(start, "$typed$close")
            editorInput.setSelection(start + 1)
            return true
        }
        // 手动敲右括号且正好落在对应左括号之后：跳过，避免出现重复的括号对。
        // 条件必须带上 text[start] == typed，否则会把用户真正想输入的字符吞掉。
        if (start > 0 && start < text.length &&
            text[start] == typed && isMatchingPair(text[start - 1], typed)
        ) {
            editorInput.setSelection(start + 1)
            return true
        }
        return false
    }

    private var enterActionExtra = 0

    /** 回车：返回是否已自行插入，并把多加的缩进量记在 [enterActionExtra]。 */
    private fun insertSmartNewline(
        text: android.text.Editable,
        caret: Int,
    ): Boolean {
        val before = text.subSequence(0, caret).toString()
        val lineStart = before.lastIndexOf('\n') + 1
        val currentLine = before.substring(lineStart)
        val indent =
            buildString {
                for (c in currentLine) {
                    if (c == ' ' || c == '\t') append(c) else break
                }
            }
        val trimmed = currentLine.trimEnd()
        val deepens =
            trimmed.endsWith("{") || trimmed.endsWith("(") ||
                trimmed.endsWith("[") || trimmed.endsWith(":")
        val extra = if (deepens) indentUnit else ""
        enterActionExtra = indent.length + extra.length
        text.insert(caret, "\n" + indent + extra)
        return true
    }

    private fun closerFor(open: Char): Char? =
        when (open) {
            '(' -> ')'
            '[' -> ']'
            '{' -> '}'
            '"' -> '"'
            '\'' -> '\''
            else -> null
        }

    private fun isMatchingPair(
        open: Char,
        close: Char,
    ): Boolean = closerFor(open) == close

    /** 编辑器头部的文字按钮。 */
    private fun editorChip(
        text: String,
        click: () -> Unit,
    ): TextView =
        label(text, 13f, onSurfaceVariant).apply {
            setTextColor(onSurfaceVariant)
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(6f) }
            isClickable = true
            setOnClickListener { click() }
            pressFeedback(pressedScale = 0.94f, pressedAlpha = 0.6f)
        }

    // -------------------------------------------------------------- 高亮与编辑增强

    /** 按当前文件的扩展名取词法规则。 */
    private fun rulesFor(file: File): LanguageRules? = CodeHighlighter.detect(file.name)

    /**
     * 代码配色：外观页选的代码主题在这里生效。
     *
     * 0 默认用主题属性（跟随深浅与主色），其余四套是固定色板，按当前深浅模式各取一套。
     */
    private fun palette(): CodePalette {
        val store =
            com.coda.mobileui.SettingsStore
                .get(host)
        val dark =
            (
                host.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK
            ) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val index = if (dark) store.codeThemeDarkIndex else store.codeThemeLightIndex
        return when (index) {
            // GitHub
            1 -> {
                if (dark) {
                    CodePalette(
                        0xFF8B949E.toInt(),
                        0xFFFF7B72.toInt(),
                        0xFFFFA657.toInt(),
                        0xFFA5D6FF.toInt(),
                        0xFF79C0FF.toInt(),
                        0xFFD2A8FF.toInt(),
                    )
                } else {
                    CodePalette(
                        0xFF6A737D.toInt(),
                        0xFFD73A49.toInt(),
                        0xFF6F42C1.toInt(),
                        0xFF032F62.toInt(),
                        0xFF005CC5.toInt(),
                        0xFF6F42C1.toInt(),
                    )
                }
            }

            // Monokai
            2 -> {
                CodePalette(
                    0xFF75715E.toInt(),
                    0xFFF92672.toInt(),
                    0xFF66D9EF.toInt(),
                    0xFFE6DB74.toInt(),
                    0xFFAE81FF.toInt(),
                    0xFFA6E22E.toInt(),
                )
            }

            // Solarized
            3 -> {
                CodePalette(
                    if (dark) 0xFF586E75.toInt() else 0xFF93A1A1.toInt(),
                    0xFF859900.toInt(),
                    0xFFB58900.toInt(),
                    0xFF2AA198.toInt(),
                    0xFFD33682.toInt(),
                    0xFF268BD2.toInt(),
                )
            }

            // One Dark
            4 -> {
                CodePalette(
                    0xFF5C6370.toInt(),
                    0xFFC678DD.toInt(),
                    0xFFE5C07B.toInt(),
                    0xFF98C379.toInt(),
                    0xFFD19A66.toInt(),
                    0xFF61AFEF.toInt(),
                )
            }

            else -> {
                themePalette()
            }
        }
    }

    /** 默认配色：全部取自主题属性，深浅与主色变化自动跟随。 */
    private fun themePalette(): CodePalette =
        CodePalette(
            comment = color(com.google.android.material.R.attr.colorOnSurfaceVariant),
            keyword = color(androidx.appcompat.R.attr.colorPrimary),
            type = color(com.google.android.material.R.attr.colorTertiary),
            string = color(com.google.android.material.R.attr.colorSecondary),
            number = color(com.google.android.material.R.attr.colorOnSurface),
            function = color(com.google.android.material.R.attr.colorOnSurface),
        )

    /** 节流后的整篇重扫；文本没到上限时就地更新 span，不重建文本。 */
    private fun runHighlight() {
        val rules = editorRules ?: return
        val text = editorInput.text ?: return
        if (text.length > CodeHighlighter.MAX_HIGHLIGHT_CHARS) {
            // 跨过上限后必须把上一次的 span 撤掉：否则旧着色留在原区间，
            // 后续编辑还会带着它伸缩，看起来像"部分代码颜色错乱"。
            CodeHighlighter.clear(text)
            return
        }
        val start = editorInput.selectionStart.coerceAtLeast(0)
        CodeHighlighter.apply(text, rules, palette(), editorEditRevision)
        // 清 span 不会动文本，但部分输入法会重置选区，这里兜一下光标位置。
        if (start <= text.length) editorInput.setSelection(start)
    }

    /** 底部状态：路径 · 大小 · 行数 · 行列 · 语言。 */
    private fun refreshCursorStatus() {
        // 只读预览（压缩包内文件）没有 editing，但它同样需要行列号：
        // 用 editing 判空会让整个状态栏在预览时完全不刷新（#514）。
        val file = editing
        // detached（文件被删）同样要刷新：否则解除绑定后状态栏整个冻住，
        // 刚算出的 previewBytes 也永远显示不出来（#793）。
        if (file == null && !readOnlyPreview && !detachedFile) return
        val text = editorInput.text ?: return
        val caret = editorInput.selectionStart.coerceAtLeast(0)
        val pos = CaretPosition.of(text, caret, editorTotalLines)
        val language = editorRules?.name
        editorStatus.text =
            buildString {
                append(file?.absolutePath ?: saved.optString("name").ifEmpty { "只读预览" })
                append(" · ")
                // 预览没有磁盘文件，用载入时算好的字节数；有文件时大小按路径缓存，
                // 不必每次按键都 stat 或重新编码整篇正文（#514）。
                append(readableSize(file?.let { cachedFileSize(it) } ?: previewBytes))
                append(" · ")
                append(pos.totalLines)
                append(" 行")
                append(" · Ln ")
                append(pos.line)
                append(", Col ")
                append(pos.column)
                if (editorCharset != Charsets.UTF_8) {
                    append(" · ")
                    append(editorCharset.name())
                }
                if (language != null) {
                    append(" · ")
                    append(language)
                }
                if (wrapEnabled) append(" · 自动换行")
            }
    }

    /** 文件大小按路径缓存：每次按键都 file.length() 是一次无谓的磁盘 stat。 */
    private var sizeCachePath: String? = null
    private var sizeCacheValue = 0L

    /** 只读预览的字节数：载入时算一次，避免每次刷新状态栏都重新编码整篇正文。 */
    private var previewBytes = 0L

    private fun cachedFileSize(file: File): Long {
        val path = file.absolutePath
        if (path == sizeCachePath) return sizeCacheValue
        sizeCachePath = path
        sizeCacheValue = runCatching { file.length() }.getOrDefault(0L)
        return sizeCacheValue
    }

    /** 转到指定行（1 起），把光标与选区落在该行行首。 */
    private fun gotoLine() {
        if (editing == null) return
        inputSheet("转到行", "", onDone = { raw ->
            val target = raw.trim().toIntOrNull() ?: return@inputSheet
            val text = editorInput.text ?: return@inputSheet
            val clamped = target.coerceIn(1, logicalLineCount(text))
            var line = 1
            var index = 0
            while (index < text.length && line < clamped) {
                if (text[index] == '\n') line++
                index++
            }
            editorInput.setSelection(index.coerceIn(0, text.length))
            editorInput.requestFocus()
            refreshEditorChrome()
        })
    }

    /** 切换自动换行。默认关（长行横向滚动），开启后按宽度折行。 */
    private fun toggleWrap() {
        setWrap(!wrapEnabled, notify = true)
    }

    /** 应用换行状态；[notify] 为 false 时用于从设置同步，不弹提示。 */
    private fun setWrap(
        wrap: Boolean,
        notify: Boolean,
    ) {
        if (wrapEnabled == wrap) return
        wrapEnabled = wrap
        val flags = editorInput.inputType
        editorInput.inputType =
            if (wrap) {
                flags or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            } else {
                flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE.inv()
            }
        editorInput.setHorizontallyScrolling(!wrap)
        // setSingleLine(false) 内部会把横向滚动重置为 false，必须放在它之后再设一次。
        editorInput.setSingleLine(false)
        editorInput.setHorizontallyScrolling(!wrap)
        editorInput.requestLayout()
        // 折行会改变显示行数，行号与当前行底都要跟着重算。
        editorInput.post { refreshEditorChrome() }
        if (notify) toast(if (wrap) "已启用自动换行" else "已关闭自动换行")
    }

    /** 把外观页的代码显示设置应用到当前编辑器；从设置页返回时也会走这里。 */
    private fun applyCodeDisplaySettings() {
        if (!::editorInput.isInitialized) return
        val store =
            com.coda.mobileui.SettingsStore
                .get(host)
        val sp =
            SettingsStore.CODE_FONT_SIZES[
                store.codeFontSizeIndex.coerceIn(SettingsStore.CODE_FONT_SIZES.indices),
            ]
        editorInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (::editorGutterText.isInitialized) editorGutterText.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (::editorGutter.isInitialized) {
            editorGutter.visibility = if (store.showLineNumbers) View.VISIBLE else View.GONE
        }
        setWrap(store.wrapLongLines, notify = false)
        // 代码主题与字号变化后要重新上色，否则 span 还是旧颜色。
        runHighlight()
        editorInput.post { refreshEditorChrome() }
    }

    private fun openFile(
        file: File,
        forceMarkdown: Boolean = false,
    ) {
        if (file.length() > MAX_EDIT_BYTES) {
            showInfo(file, "文件过大，未打开")
            return
        }
        // 浏览与编辑是两种页面：这里只把文件交给编辑器标签页，不在本页内换模式。
        host.openEditor(file.absolutePath, preview = true, markdown = forceMarkdown)
    }

    /**
     * 点开一个非目录、非已知压缩包的文件时该怎么打开。
     *
     * 顺序按需求定，且"系统有没有打开方式"优先于"按内容当压缩包"：
     * 1. 先判断是不是文本——文本仍进内置编辑器（这是本项目的主场）；
     * 2. 不是文本时，只要系统里有应用能接（ACTION_VIEW 或 ACTION_SEND），就交给系统；
     * 3. 系统也接不了，才把它当 ZIP 试一次。
     *
     * 注意不能靠"readText 是否抛异常"来区分文本与二进制：任意字节都能被解码成乱码
     * 且不报错，那样二进制永远走不到第 2 步，全被塞进编辑器里显示乱码。
     */
    private fun preferredOpenMode(file: File): String {
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return OPEN_AUTO
        return openModePrefs().getString("ext.$ext", OPEN_AUTO) ?: OPEN_AUTO
    }

    private fun openModePrefs() = host.getSharedPreferences("file_open_modes", android.content.Context.MODE_PRIVATE)

    /** 打开方式：本次使用或设为该后缀的默认。 */
    private fun showOpenWith(file: File) {
        val ext = file.extension.lowercase()
        val currentMode = preferredOpenMode(file)
        val sheet = sheet().title("打开方式").subtitle(if (ext.isEmpty()) file.name else ".$ext 文件")
        val options =
            listOf(
                Triple(OPEN_AUTO, "自动", "按后缀与内容选择合适的打开方式"),
                Triple(OPEN_MARKDOWN, "Markdown 编辑器", "编辑 Markdown 源码并渲染预览"),
                Triple(OPEN_EDITOR, "代码编辑器", "查看或编辑代码与纯文本内容"),
                Triple(OPEN_SYSTEM, "系统应用", "调用设备上的其他应用"),
                Triple(OPEN_ARCHIVE, "压缩包", "浏览包内目录，不解压"),
            )
        sheet.content { column ->
            column.removeAllViews()
            options.forEach { (mode, title, subtitle) ->
                column.addView(
                    actionRowInSheet(
                        if (mode == currentMode) "$title（当前默认）" else title,
                        if (mode == OPEN_ARCHIVE) R.drawable.ic_archive else R.drawable.ic_file,
                    ) {
                        sheet.dismiss()
                        applyOpenMode(file, mode)
                    },
                )
                if (mode != currentMode) {
                    column.addView(
                        actionRowInSheet("将${title}设为默认", R.drawable.ic_check) {
                            sheet.dismiss()
                            if (ext.isEmpty()) {
                                toast("无后缀文件不能设置默认打开方式")
                            } else {
                                openModePrefs().edit().putString("ext.$ext", mode).apply()
                                toast(".$ext 文件默认使用$title")
                                applyOpenMode(file, mode)
                            }
                        },
                    )
                }
            }
            if (ext.isNotEmpty() && currentMode != OPEN_AUTO) {
                column.addView(
                    actionRowInSheet("恢复自动选择", R.drawable.ic_refresh) {
                        sheet.dismiss()
                        openModePrefs().edit().remove("ext.$ext").apply()
                        toast("已恢复 .$ext 文件的自动打开方式")
                    },
                )
            }
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    private fun applyOpenMode(
        file: File,
        mode: String,
    ) {
        when (mode) {
            OPEN_MARKDOWN -> openFile(file, forceMarkdown = true)
            OPEN_EDITOR -> openFile(file)
            OPEN_ARCHIVE -> enterArchive(file)
            OPEN_SYSTEM -> if (!openWithSystem(file)) toast("没有应用能打开这个文件")
            else -> openFileSmart(file)
        }
    }

    private fun openFileSmart(file: File) {
        when (preferredOpenMode(file)) {
            OPEN_MARKDOWN -> {
                openFile(file, forceMarkdown = true)
                return
            }

            OPEN_EDITOR -> {
                openFile(file)
                return
            }

            OPEN_ARCHIVE -> {
                enterArchive(file)
                return
            }

            OPEN_SYSTEM -> {
                if (openWithSystem(file)) return
                toast("没有应用能打开这个文件")
                return
            }
        }
        val textual = isProbablyText(file)
        if (textual && file.length() <= MAX_EDIT_BYTES) {
            readInto(
                file,
                onFail = { note ->
                    if (!openWithSystem(file)) tryArchiveByContent(file) { showInfo(file, note) }
                },
                // 正文已经读出来了，交给编辑器标签直接用，避免同一文件读两遍。
                done = { text, charset, lossy ->
                    if (lossy) {
                        // 编码无法识别：不预读，交给编辑器页自己重读一遍，让它记录
                        // 「不可安全保存」；把带替换字符的正文预读过去会绕过这层保护。
                        host.openEditor(file.absolutePath, preview = true, markdown = isMarkdownFile(file))
                    } else {
                        host.openEditor(
                            file.absolutePath,
                            preview = true,
                            markdown = isMarkdownFile(file),
                            prefetchedText = text,
                            prefetchedCharset = charset,
                        )
                    }
                },
            )
            return
        }
        // 二进制，或大到不该塞进编辑器：先问系统
        if (openWithSystem(file)) return
        tryArchiveByContent(file) {
            if (textual) {
                showInfo(file, "文件过大，未打开")
            } else {
                showInfo(file, "没有应用能打开这个文件")
            }
        }
    }

    /**
     * 粗略判断是否文本。
     *
     * 只看前 4KB：出现 NUL 字节即判为二进制（UTF-16 文本会因此被误判，但工作区里
     * UTF-16 源码极少，而把二进制误当文本的代价更大——满屏乱码还挡住系统打开）。
     * 同时统计不可打印控制字符比例，超过 10% 也判为二进制。
     */
    private fun isProbablyText(file: File): Boolean {
        val probe =
            runCatching {
                java.io.FileInputStream(file).use { input ->
                    val buf = ByteArray(4096)
                    val n = input.read(buf)
                    if (n <= 0) ByteArray(0) else buf.copyOf(n)
                }
            }.getOrNull() ?: return false
        if (probe.isEmpty()) return true
        var suspicious = 0
        for (b in probe) {
            val v = b.toInt() and 0xFF
            if (v == 0) return false
            // 允许常见的空白控制符，其余控制字符计入可疑
            val control = v < 0x09 || (v > 0x0D && v < 0x20)
            if (control) suspicious++
        }
        return suspicious * 100 / probe.size <= 10
    }

    /**
     * 内容像 ZIP 就按压缩包打开。
     *
     * 只在这里被调用，调用前已经确认过"系统没有应用能接"——所以这个函数不做二次询问，
     * 命中就直接进包内浏览。
     *
     * 列条目放后台（#91）：`ZipFile` 遍历大 pack 会卡主线程。
     * 不命中或读取失败时走 [onMiss]，由调用方给"打不开"的提示。
     */
    private fun tryArchiveByContent(
        file: File,
        onMiss: () -> Unit,
    ) {
        if (!ArchiveKit.looksLikeZip(file)) {
            onMiss()
            return
        }
        toast("正在识别…")
        host.background(
            // 先确认真的能列出条目：有些文件只是碰巧以 PK 开头，ZipFile 会抛异常。
            work = { runCatching { ArchiveKit.list(file, "", host.env, ArchiveKit.Kind.ZIP) }.getOrDefault(emptyList()) },
            then = { entries ->
                if (entries.isEmpty()) {
                    onMiss()
                } else {
                    toast("按压缩包打开")
                    enterArchive(file, ArchiveKit.Kind.ZIP)
                }
            },
            onError = onMiss,
        )
    }

    /**
     * 交给系统应用打开。
     *
     * 返回是否真的发起了：没有应用能处理时返回 false，让调用方继续尝试别的方式。
     * 走 FileProvider 而不是 file://——后者从 Android N 起跨应用会被直接拒绝。
     *
     * 判断"有没有应用能接"必须用具体 MIME：通配星号会命中几乎所有应用，
     * 等于把"系统打不开"永远判成"能打开"，后面的 ZIP 兜底就再也走不到了。
     * 后缀认不出来时，用 application/octet-stream（通用二进制）去问，
     * 只统计真正声明支持二进制的应用。
     */
    private fun openWithSystem(file: File): Boolean {
        // 区分两种失败：不在共享范围内可以安静回退到 ZIP 兜底；
        // Provider 配置错误则所有文件都会失败，必须留下明确线索（#554）。
        val uri =
            when (val r = runCatching { WorkspaceFiles.explain(host, file) }.getOrNull()) {
                is WorkspaceFiles.Result.Ok -> {
                    r.uri
                }

                is WorkspaceFiles.Result.ProviderError -> {
                    toast("文件共享组件异常：${r.reason}")
                    return false
                }

                else -> {
                    return false
                }
            }
        val mime = mimeOf(file)
        val view =
            android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        if (hasHandler(view)) {
            runCatching { host.startActivity(view) }.onSuccess { return true }
        }
        // 没有明确的查看者时，再试一次"发送/分享"，很多文件管理器只注册了 SEND。
        val send =
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        if (!hasHandler(send)) return false
        return runCatching {
            host.startActivity(android.content.Intent.createChooser(send, file.name))
            true
        }.getOrDefault(false)
    }

    /**
     * 是否有应用真的能处理这个 Intent。
     *
     * 排除掉我们自己：本应用也会在某些 MIME 上注册（比如自己声明的 intent-filter），
     * 若把自己算进去，就会"自己打开自己"并形成一次无意义的跳转。
     */
    private fun hasHandler(intent: android.content.Intent): Boolean =
        host.packageManager
            .queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo.packageName != host.packageName }

    /**
     * 按后缀给 MIME。
     *
     * 认不出后缀时给 application/octet-stream 而不是通配星号：前者是"通用二进制"，
     * 只有确实支持二进制的应用会响应；通配会匹配到几乎所有应用（包括纯文本编辑器），
     * 让"系统没有打开方式"这个判断失去意义。
     */
    private fun mimeOf(file: File): String {
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        val fromMap =
            android.webkit.MimeTypeMap
                .getSingleton()
                .getMimeTypeFromExtension(ext)
        return fromMap ?: "application/octet-stream"
    }

    /**
     * 读回文本内容；失败时走 onFail，不会静默。
     *
     * 同时识别编码：先按 UTF-8 严格解码，失败再试 GBK。识别结果随正文一起返回，
     * 保存时按同一编码写回——否则 GBK 文件里的汉字会被 U+FFFD 覆盖成不可逆的乱码。
     */
    private fun readInto(
        file: File,
        onFail: (String) -> Unit,
        done: (String, java.nio.charset.Charset, Boolean) -> Unit,
    ) {
        host.background(
            work = {
                runCatching { file.readBytes() }
                    .fold(
                        { bytes ->
                            val decoded = decodeText(bytes)
                            Read(decoded.text, "", decoded.charset, decoded.lossy)
                        },
                        { Read(null, "无法读取，可能是二进制文件", Charsets.UTF_8) },
                    )
            },
            then = { result ->
                val content = result.text
                if (content == null) onFail(result.note) else done(content, result.charset, result.lossy)
            },
        )
    }

    /** 解码结果；[lossy] 表示严格解码全失败、正文含 U+FFFD 替换字符（OCR）。 */
    private data class Decoded(
        val text: String,
        val charset: java.nio.charset.Charset,
        val lossy: Boolean,
    )

    /**
     * 按 BOM、UTF-8、GBK 的顺序识别编码；都不成立时按 UTF-8 带替换解码并标记 lossy。
     *
     * lossy 必须一路传到编辑器：带 U+FFFD 的正文若按 UTF-8 写回，磁盘原文会被
     * 替换字符覆盖且不可逆，保存入口要据此拒绝写盘（OCR）。
     */
    private fun decodeText(bytes: ByteArray): Decoded {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            val body = bytes.copyOfRange(3, bytes.size)
            val strict = strictlyDecode(body, Charsets.UTF_8)
            return if (strict != null) {
                Decoded(strict, Charsets.UTF_8, false)
            } else {
                // BOM 说是 UTF-8、正文却有非法字节：仍展示替换后的内容，但不许写回。
                Decoded(String(body, Charsets.UTF_8), Charsets.UTF_8, true)
            }
        }
        strictlyDecode(bytes, Charsets.UTF_8)?.let { return Decoded(it, Charsets.UTF_8, false) }
        val gbk =
            runCatching {
                java.nio.charset.Charset
                    .forName("GBK")
            }.getOrNull()
        if (gbk != null) {
            strictlyDecode(bytes, gbk)?.let { return Decoded(it, gbk, false) }
        }
        // 两种严格解码都失败：不是可确定的文本编码（其他旧编码或近二进制内容）。
        // 带替换的结果只用于查看，lossy=true 让保存被拒绝，避免 U+FFFD 回写毁掉原文。
        return Decoded(String(bytes, Charsets.UTF_8), Charsets.UTF_8, true)
    }

    /** 严格解码：遇到非法字节返回 null，而不是悄悄替换成 U+FFFD。 */
    private fun strictlyDecode(
        bytes: ByteArray,
        charset: java.nio.charset.Charset,
    ): String? =
        runCatching {
            charset
                .newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()

    private fun showEditor(
        file: File,
        content: String,
        markdown: Boolean = false,
        charset: java.nio.charset.Charset = Charsets.UTF_8,
        lossy: Boolean = false,
    ) {
        editing = file
        // 重开同一文件也要作废在途重载：editing === file 挡不住这种情况。
        reloadGeneration++
        markdownMode = markdown
        readOnlyPreview = false
        detachedFile = false
        detachedName = ""
        externalConflict = false
        editorCharset = charset
        editorLossyDecode = lossy
        originalText = content
        loadedMtime = runCatching { file.lastModified() }.getOrDefault(0L)
        sizeCachePath = null
        dirty = false
        editorRules = rulesFor(file)
        indentUnit = if (editorRules == null) "    " else detectIndentUnit(content)
        editorTitle.text = file.name
        // 加载期间关掉输入辅助，否则程序化 setText 也会被自动配对规则碰到。
        suppressEdits = true
        editorInput.setText(content)
        editorInput.setSelection(0)
        suppressEdits = false
        editor.visibility = View.VISIBLE
        editorBody.visibility = View.VISIBLE
        markdownPreview.visibility = View.GONE
        editorTitle.text = if (markdown) "${file.name} · Markdown" else file.name
        // 统一由标题函数拼装，避免覆盖 Markdown 标识或脏点。
        refreshEditorTitle()
        if (lossy) toast("文件编码无法识别，已按只读查看；保存会损坏原文，已禁用")
        runHighlight()
        // 当前行底、行号与参考线要靠布局里的行位置，等这一帧量完再上一次。
        editorInput.post { refreshEditorChrome() }
    }

    /**
     * 保存编辑器内容。
     *
     * 写盘放后台：编辑器上限是 MAX_EDIT_BYTES，主线程同步 writeText 在这个量级上
     * 会直接卡住界面，慢存储上更明显。
     */
    private fun saveEditor(onDone: ((Boolean) -> Unit)? = null) {
        // 关标签/切工作区都会走这里，先把去抖中的判脏落实（#791）。
        flushDirty()
        // 有损解码的正文含 U+FFFD：写回会把替换字符固化到磁盘、原文不可逆丢失，
        // 在进入保存策略前直接拦住（OCR）。
        if (editorLossyDecode) {
            toast("文件编码无法识别，保存会损坏原文，已阻止保存")
            onDone?.invoke(false)
            return
        }
        val verdict =
            EditorSavePolicy.decide(
                EditorSavePolicy.State(
                    readOnlyPreview = readOnlyPreview,
                    hasTarget = editing != null,
                    detached = detachedFile,
                    dirty = dirty,
                    externalConflict = externalConflict,
                ),
            )
        when (verdict) {
            EditorSavePolicy.Verdict.BLOCKED_ARCHIVE -> {
                toast("压缩包内文件只读，无法保存")
                onDone?.invoke(false)
                return
            }

            EditorSavePolicy.Verdict.BLOCKED_DETACHED -> {
                // 与压缩包只读分开（#793）：这里是「文件被删了」，正文还在，
                // 用压缩包的文案会把用户引向完全错误的方向。
                toast("文件已被删除，无法写回；可复制正文后另存为新文件")
                onDone?.invoke(false)
                return
            }

            EditorSavePolicy.Verdict.CONFIRM_OVERWRITE -> {
                // 兑现提示里承诺的「保存前会再确认」（#789）：此前只写标志不读，
                // 脏编辑器会静默覆盖外部改动，不可逆。
                // 标志不在这里清：写盘可能失败（例如 GBK 编码不了），
                // 清早了下次保存就直接覆盖，确认形同虚设。改由写成功回调清。
                confirmOverwriteExternal { yes ->
                    if (yes) writeEditor(onDone) else onDone?.invoke(false)
                }
                return
            }

            EditorSavePolicy.Verdict.SAVE -> {
                Unit
            }
        }
        writeEditor(onDone)
    }

    /** 覆盖外部改动前的确认（#789）。 */
    private fun confirmOverwriteExternal(onChoice: (Boolean) -> Unit) {
        // CodaSheet.dismiss() 在退出动画结束时也会派发 onDismiss，
        // 所以三个出口必须共用一次性守卫：否则「覆盖保存」之后还会再来一次 false，
        // 把 requestLeaveEditor 里已答应关闭的流程又取消掉。
        var answered = false

        fun choose(yes: Boolean) {
            if (answered) return
            answered = true
            onChoice(yes)
        }
        val sheet =
            sheet()
                .compact()
                .title("磁盘上的文件已被修改")
                .subtitle("保存会用当前编辑内容覆盖外部改动，此操作不可撤销")
        sheet.secondaryAction("取消") {
            sheet.dismiss()
            choose(false)
        }
        sheet.primaryAction("覆盖保存") {
            sheet.dismiss()
            choose(true)
        }
        // 点遮罩或返回键等于取消：不能把「没选」当成同意覆盖。
        sheet.onDismiss { choose(false) }
        sheet.show()
    }

    /** 真正落盘：编码 REPORT + 原子写（#790）。 */
    private fun writeEditor(onDone: ((Boolean) -> Unit)?) {
        val file =
            editing ?: run {
                onDone?.invoke(false)
                return
            }
        val text = editorInput.text.toString()
        val charset = editorCharset
        // 编码在主线程做：编辑器上限 MAX_EDIT_BYTES，转字节的开销远小于写盘，
        // 而失败要立刻给出可见提示，不能等到后台回来才说。
        val encoded = EditorSavePolicy.encode(text, charset)
        if (!encoded.ok) {
            toast("${encoded.error}；请改用 UTF-8 保存或移除这些字符")
            onDone?.invoke(false)
            return
        }
        host.background(
            // 按读入时识别到的编码写回，且先写临时文件再改名（#790）：
            // 原地截断遇到进程中断会把原文一起丢掉。
            work = { EditorSavePolicy.writeAtomic(file, encoded.bytes!!) },
            then = { ok ->
                if (ok) {
                    originalText = text
                    // 冲突只在写成功后才算处理完（#789）：写失败时留着标志，
                    // 下次保存仍会确认，不会因为「试过一次」就静默覆盖外部改动。
                    externalConflict = false
                    // 写盘之后刷新基线，避免切回来时把自己刚写的内容当成"磁盘被改过"。
                    loadedMtime = runCatching { file.lastModified() }.getOrDefault(loadedMtime)
                    sizeCachePath = null
                    dirty = editorInput.text.toString() != text
                    refreshEditorTitle()
                    refreshCursorStatus()
                    toast(if (dirty) "已保存先前内容，当前修改未保存" else "已保存")
                } else {
                    toast("保存失败")
                }
                onDone?.invoke(ok)
            },
            onError = {
                toast("保存失败")
                onDone?.invoke(false)
            },
        )
    }

    /**
     * 编辑器是否有未保存修改：供关闭标签、切换工作区前询问。
     *
     * 必须先把去抖中的比较落实（#791）：等长替换只会在 200ms 后才跑 compareDirty，
     * 那个窗口里 dirty 仍是 false，替换后立刻关标签就会丢掉编辑。
     * detached（文件被删）也算有正文要问（#793）。
     */
    fun hasUnsavedEditor(): Boolean {
        if (editing == null && !detachedFile) return false
        flushDirty()
        return dirty
    }

    /** 立刻结算去抖中的判脏，不等 200ms（#791）。 */
    private fun flushDirty() {
        if (suppressEdits || readOnlyPreview) return
        if (editing == null && !detachedFile) return
        editorInput.removeCallbacks(dirtyTick)
        val changed =
            EditorSavePolicy.isDirty(
                original = originalText,
                current = editorInput.text?.toString() ?: "",
                debouncePending = true,
            )
        if (changed != dirty) {
            dirty = changed
            refreshEditorTitle()
        }
    }

    /** 关闭前询问；回调 true 才继续关闭。 */
    fun requestLeaveEditor(onDone: (Boolean) -> Unit) {
        // 先结算去抖中的判脏（#791），否则等长替换后的编辑会被当成干净。
        flushDirty()
        val file = editing
        if ((file == null && !detachedFile) || !dirty) {
            onDone(true)
            return
        }
        var answered = false
        // 用户是否已经点过某个动作。dismiss 的 onDismiss 迟到，不能覆盖已做的选择。
        var acted = false

        fun finish(ok: Boolean) {
            if (answered) return
            answered = true
            onDone(ok)
        }
        // detached（文件被删）也要问（#793）：正文还在，直接关掉就没了。
        val sheet = sheet().title("未保存的修改").subtitle(file?.name ?: "已删除的文件")
        sheet.content { column ->
            column.addView(
                label(
                    if (file == null) "文件已被删除，正文无法写回；关闭会丢失这些内容。" else "关闭前可以先把修改写回文件。",
                    13f,
                    onSurfaceVariant,
                ),
            )
        }
        sheet.primaryAction(if (file == null) "仍然关闭" else "保存并关闭") {
            // 先标记「已做出选择」再 dismiss：dismiss 会在动画结束时派发 onDismiss，
            // 那时保存确认框可能还开着，finish(false) 会把 answered 抢先锁死，
            // 导致保存成功后标签再也关不掉。
            acted = true
            sheet.dismiss()
            if (file == null) {
                dirty = false
                finish(true)
            } else {
                saveEditor { ok -> if (ok) finish(true) }
            }
        }
        sheet.secondaryAction("放弃修改") {
            acted = true
            sheet.dismiss()
            dirty = false
            finish(true)
        }
        // 点遮罩或返回键等于取消：不关闭标签。已经选过就不再反悔。
        sheet.onDismiss { if (!acted) finish(false) }
        sheet.show()
    }

    private fun closeEditor() {
        val file = editing
        // detached（文件被删）也要问（#793）：这是返回键与菜单关闭走的路径，
        // 只判 file != null 会让正文被静默丢弃。
        if ((file != null || detachedFile) && editorInput.text.toString() != originalText) {
            val sheet = sheet().title("未保存的修改").subtitle(file?.name ?: "已删除的文件")
            sheet.content { column ->
                column.addView(
                    label(
                        if (file == null) "文件已被删除，正文无法写回；关闭会丢失这些内容。" else "关闭前可以先把修改写回文件。",
                        13f,
                        onSurfaceVariant,
                    ),
                )
            }
            sheet.primaryAction(if (file == null) "仍然关闭" else "保存并关闭") {
                sheet.dismiss()
                if (file == null) {
                    leaveEditor()
                } else {
                    // 写盘成功才关标签：失败时保留编辑状态与光标，用户还能重试。
                    saveEditor { ok -> if (ok) leaveEditor() }
                }
            }
            sheet.secondaryAction("放弃修改") {
                sheet.dismiss()
                leaveEditor()
            }
            sheet.show()
            return
        }
        leaveEditor()
    }

    private fun leaveEditor() {
        editing = null
        reloadGeneration++
        readOnlyPreview = false
        detachedFile = false
        detachedName = ""
        externalConflict = false
        editorLossyDecode = false
        originalText = ""
        editorRules = null
        dirty = false
        indentUnit = "    "
        suppressEdits = true
        editorInput.setText("")
        suppressEdits = false
        editor.visibility = View.GONE
        // 编辑器页：关掉这块内容就是关掉这个标签，没有"退回列表"这一层。
        if (editorOnly) {
            host.closePage(this)
            return
        }
        renderList()
    }

    private fun showInfo(
        file: File,
        note: String,
    ) {
        val sheet = sheet().title(file.name).subtitle(file.absolutePath)
        sheet.content { column ->
            column.removeAllViews()
            column.addView(label(note, 13f, onSurfaceVariant))
            column.addView(
                label("大小 ${readableSize(file.length())}", 12f, onSurfaceVariant).apply {
                    setPadding(0, dp(8f), 0, 0)
                },
            )
            column.addView(
                label("修改时间 ${timeFormat.format(Date(file.lastModified()))}", 12f, onSurfaceVariant).apply {
                    setPadding(0, dp(2f), 0, 0)
                },
            )
        }
        sheet.primaryAction("以文本打开") {
            sheet.dismiss()
            host.openEditor(file.absolutePath)
        }
        sheet.secondaryAction("关闭") { sheet.dismiss() }
        sheet.show()
    }

    // ---------------------------------------------------------------- 工具

    private fun readableSize(bytes: Long): String =
        when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }

    private fun hint(text: String): TextView =
        label(text, 13f, onSurfaceVariant).apply {
            setPadding(dp(32f), dp(2f), dp(16f), dp(10f))
        }

    private fun toast(text: String) {
        android.widget.Toast
            .makeText(host, text, android.widget.Toast.LENGTH_SHORT)
            .show()
    }

    /**
     * 目录列举阶段在后台算好的条目信息（OCR）。
     *
     * 渲染行时用的子目录项数、大小、修改时间全部来自这里：否则每渲染一条就要在
     * 主线程上 stat / 读一次子目录，条目多的目录会成百上千次阻塞 IO。
     */
    private data class EntryInfo(
        val file: File,
        val isDir: Boolean,
        val isArchive: Boolean,
        val childCount: Int,
        val length: Long,
        val modifiedAt: Long,
    )

    private data class Read(
        val text: String?,
        val note: String,
        val charset: java.nio.charset.Charset = Charsets.UTF_8,
        val lossy: Boolean = false,
    )

    internal companion object {
        const val MAX_EDIT_BYTES = 2L * 1024 * 1024
        const val OPEN_AUTO = "auto"
        const val OPEN_MARKDOWN = "markdown"
        const val OPEN_EDITOR = "editor"
        const val OPEN_SYSTEM = "system"
        const val OPEN_ARCHIVE = "archive"

        /** 单次解压的累计写出上限。防止解压炸弹把磁盘写满。 */
        const val MAX_EXTRACT_BYTES = 2L * 1024 * 1024 * 1024

        const val TAG = "WorkspaceFiles"
    }
}
