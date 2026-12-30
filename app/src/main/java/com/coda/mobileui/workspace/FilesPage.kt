package com.coda.mobileui.workspace

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.TextView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.coda.mobileui.MarkdownRender
import com.coda.mobileui.R
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.ArchiveKit
import com.coda.mobileui.core.TarLinkSafety
import com.coda.mobileui.core.TarListing
import com.coda.mobileui.ui.MotionM3
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** null 还可能表示读取失败，不能与真正的空目录混淆。 */
internal fun filesEmptyMessage(
    fileCount: Int?,
    loading: Boolean,
): String? = if (!loading && fileCount == 0) "此目录下没有文件" else null

/**
 * 文件页：逐级浏览、查看与编辑文本、重命名、移动、删除与新建。
 *
 * 界面是 Compose（#1136）；浏览/编辑/压缩包/文件操作这些逻辑仍是本类的方法，它们改
 * Compose 状态，界面自动重组。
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

    // ------------------------------------------------------------ 浏览状态

    private var current by mutableStateOf(host.root)

    /** 右栏当前路径。双栏开启后，另一栏的位置独立维护，切换目录不动它。 */
    private var rightDir by mutableStateOf<File?>(null)

    /** 当前在活动的那一栏。文件操作作用在这一栏，另一栏作为移动/复制的目标。 */
    private var activeSide by mutableStateOf(Side.LEFT)

    /**
     * 是否启用双栏。
     *
     * 双栏是默认布局（#1005）：之前按 `smallestScreenWidthDp >= 600` 判定，手机永远
     * 落到单栏，用户看到的「双栏不见了」就是这个默认值。手机上切到单栏的选择会随
     * 标签状态保存，下次回来仍是他自己选的布局，不会被默认值覆盖。
     */
    private var dualPane by mutableStateOf(true)

    /** 左栏目录内容；null 表示还在读或读失败。 */
    private var children by mutableStateOf<List<EntryInfo>?>(null)
    private var leftLoading by mutableStateOf(false)

    /** 右栏目录内容；null 表示还在读或读失败。 */
    private var rightChildren by mutableStateOf<List<EntryInfo>?>(null)
    private var rightLoading by mutableStateOf(false)

    /** 当前选中的文件（用于复制/移动到另一栏）。 */
    private var selectedFile by mutableStateOf<File?>(null)

    /** 正在浏览的压缩包（null 表示在普通目录里）。 */
    private var archive by mutableStateOf<File?>(null)

    /** 包内当前路径，空串表示压缩包根。 */
    private var archivePath by mutableStateOf("")

    /**
     * 这个包是怎么被认出来的。
     *
     * 后缀明确是压缩包时为对应类型；后缀不认识但内容像 zip 时记 [ArchiveKit.Kind.ZIP]，
     * 后续列目录/读文件都按它走，不会再因为后缀回落到"不认识"。
     */
    private var archiveKind: ArchiveKit.Kind = ArchiveKit.Kind.UNKNOWN
    private var archiveEntries by mutableStateOf<List<ArchiveKit.Entry>?>(null)
    private var archiveLoading by mutableStateOf(false)

    // 每栏只保留当前位置，切换标签或重新列举时保留，进入其他目录时从第一项开始。
    private class PaneScroll {
        private var location: Pair<File, String?>? = null
        var state = LazyListState()
            private set

        /** 返回位置是否变化；换目录时也不能沿用旧的可点条目。 */
        fun navigateTo(
            file: File,
            archivePath: String? = null,
        ): Boolean {
            val target = file to archivePath
            if (target == location) return false
            if (location != null) state = LazyListState()
            location = target
            return true
        }
    }

    private val leftScroll by lazy { PaneScroll() }
    private val rightScroll by lazy { PaneScroll() }
    private var editorVScroll by mutableStateOf(ScrollState(0))
    private var editorHScroll by mutableStateOf(ScrollState(0))

    private enum class Side { LEFT, RIGHT }

    // ------------------------------------------------------------ 编辑器状态

    private var editorVisible by mutableStateOf(false)
    private var editorText by mutableStateOf(TextFieldValue(""))
    private var editorTitle by mutableStateOf("")
    private var editorStatus by mutableStateOf("")
    private var dirty by mutableStateOf(false)
    private var markdownEditing by mutableStateOf(false)
    private var previewVisible by mutableStateOf(false)
    private var editorRules by mutableStateOf<LanguageRules?>(null)
    private var wrapEnabled by mutableStateOf(false)
    private var showLineNumbers by mutableStateOf(true)
    private var codeSizeSp by mutableStateOf(13f)
    private var editorResetTick by mutableIntStateOf(0)
    private var prepared = false
    private var initialLoadStarted = false

    /** 目录列举的代际（#64）：切目录后旧结果不再写入列表。 */
    private var listGeneration = 0

    /** 压缩包列举的代际（#91）：包内切目录或退包后旧结果作废。 */
    private var archiveGeneration = 0

    /** 右栏目录列举的代际（OCR）：右栏切目录后旧结果作废，不能覆盖新目录。 */
    private var rightListGeneration = 0

    /** 两栏、包内预览和按内容识别 ZIP 都会触发导航，只有最后一次打开可以切标签。 */
    internal var openGeneration = 0L
        private set

    private var editing by mutableStateOf<File?>(null)

    // 重建时仍在保存的旧队列可能已经写盘；基线未知时按脏处理，直到新队列保存成功。
    private var originalText: String? = ""

    /** 只统计正文编辑；保存期间改过又改回来也不能沿用之前的关闭许可。 */
    internal var editorEditRevision = 0L
        private set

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
    private var editorLossyDecode by mutableStateOf(false)

    /** 首读完成才绑定文件；包内预览、已删除文件和有损解码只允许选择、复制。 */
    private val editorWritable: Boolean get() = editing != null && !editorLossyDecode

    /** 逻辑总行数（OCR #821）：文本变化时增量维护，光标移动不再全文扫。 */
    private var editorTotalLines = 1

    /** 这一份文件实际用的缩进单位（制表符或若干空格），供参考线与回车缩进使用。 */
    private var indentUnit = "    "

    /** 长度没变时的脏比较：合并到一次，避免每个字符都整篇比较。 */
    private val dirtyTick = Runnable { compareDirty() }
    private val main = Handler(Looper.getMainLooper())

    /** 压缩包内预览：不可写，保存与关闭都不该走正常文件流程。 */
    private var readOnlyPreview = false

    /** 重载、移动、解除绑定和关闭均令旧页面的在途保存失效，同路径重开也不例外。 */
    private var saves: EditorSaveQueue? = null
        set(value) {
            field?.close()
            field = value
            reloadGeneration++
            conflictVersion = null
        }

    private var reloadGeneration = 0
    private var conflictVersion: String? = null

    /**
     * 目标文件已被删除，但正文留在编辑框里（#793）。
     *
     * 不复用 [readOnlyPreview]：那条分支会强清 dirty，关标签时把未保存编辑
     * 当成干净直接丢弃，保存提示还会说「压缩包内文件只读」。
     */
    private var detachedFile = false

    /** detach 时的文件名：持久化与标签栏都靠它，见 [detachDeletedFile]。 */
    private var detachedName = ""

    /** 文件大小按路径缓存：每次按键都 file.length() 是一次无谓的磁盘 stat。 */
    private var sizeCachePath: String? = null
    private var sizeCacheValue = 0L

    /** 只读预览的字节数：载入时算一次，避免每次刷新状态栏都重新编码整篇正文。 */
    private var previewBytes = 0L

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    // ------------------------------------------------------------ 生命周期

    /**
     * 首次展示前把状态恢复好（构造期不碰 open 属性 editorOnly）。
     *
     * 有意只在实例生命周期内跑一次：`resolveInitial()` 只读 `saved` 里的路径、不依赖屏幕配置，
     * `dualPane` 也来自持久化状态，所以配置变化重建 Activity 时沿用同一份页面状态即可（OCR medium）。
     */
    private fun ensurePrepared() {
        if (prepared) return
        prepared = true
        if (editorOnly) {
            editorVisible = true
            applyCodeDisplaySettings()
            return
        }
        // 默认双栏（#1005）；用户在菜单里切过单栏就把那个选择记在状态里，
        // 切回来时沿用，不再被默认值顶回去。
        if (saved.has("dualPane")) dualPane = saved.optBoolean("dualPane", true)
        current = resolveInitial()
    }

    override fun onShown() = onShown(prefetched = null)

    internal fun onShown(prefetched: EditorContent?) {
        ensurePrepared()
        if (editorOnly) {
            // 从设置页返回时同步代码字号、行号、换行与代码主题。
            applyCodeDisplaySettings()
            if (!initialLoadStarted) {
                initialLoadStarted = true
                loadFileFromState(prefetched)
            } else {
                refreshEditorIfChangedOnDisk()
            }
            return
        }
        renderList()
        renderRightPane()
    }

    override fun onBack(): Boolean {
        if (editorVisible) {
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
        // 未显示过的标签尚未读取目录/布局，编辑器首次显示时也可能还在异步读文件。
        // 直接返回原对象，persist 会跳过原地更新并在写盘前统一深拷贝；不能用根目录覆盖它。
        if (!prepared || (editorOnly && editing == null && !detachedFile)) return saved
        val state =
            JSONObject()
                .put("path", current.absolutePath)
                .put("rightPath", rightDir?.absolutePath ?: "")
                // 布局选择要记住（#1005）：默认值改成双栏后，用户手动切到单栏
                // 如果不持久化，切标签回来又会变回双栏。
                .put("dualPane", dualPane)
        // 编辑器页持久化的必须是被编辑文件，不是工作区根：否则重启后标签被当成
        // 「文件已不存在」，用户的标签直接消失。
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
                .put("markdown", markdownEditing)
        } else if (file != null && (editorOnly || editorVisible)) {
            state.put("path", file.absolutePath).put("markdown", markdownEditing)
        }
        return state
    }

    /** 草稿只进 Activity 快照，不进公开目录的 workspace.json。返回正文和基线占用的字符数。 */
    internal fun saveEditorDraft(draft: Bundle): Long {
        if (!hasUnsavedEditor() && !detachedFile) return 0L
        val baseline = originalText.takeUnless { saves?.busy == true }
        draft.putString("text", editorText.text)
        draft.putString("original", baseline)
        draft.putInt("start", editorText.selection.start)
        draft.putInt("end", editorText.selection.end)
        draft.putLong("revision", editorEditRevision)
        draft.putString("charset", editorCharset.name())
        draft.putBoolean("lossy", editorLossyDecode)
        draft.putString("version", saves?.version)
        draft.putString("conflict", conflictVersion)
        return editorText.text.length.toLong() + (baseline?.length ?: 0)
    }

    /** 后台页也要立即绑定：首次显示前就可能遇到关闭全部标签或切根的确认。 */
    internal fun restoreEditorDraft(draft: Bundle) {
        val text = draft.getString("text") ?: return
        val file = saved.optString("path").takeIf { it.isNotEmpty() }?.let { File(it) }
        val content =
            EditorContent(
                text,
                charset(draft.getString("charset") ?: "UTF-8"),
                draft.getBoolean("lossy"),
                draft.getString("version").orEmpty(),
            )
        ensurePrepared()
        initialLoadStarted = true
        showEditor(file, content, saved.optBoolean("markdown"), draft)
    }

    override fun menuItems(): List<String> =
        if (editorVisible) {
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
                if (editorVisible) {
                    refreshEditorIfChangedOnDisk()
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
                renderRightPane()
                renderList()
            }

            "切换为单栏" -> {
                dualPane = false
                activeSide = Side.LEFT
                renderList()
            }
        }
    }

    // ------------------------------------------------------------ 界面（Compose）

    @Composable
    override fun Content(backdrop: LayerBackdrop) = FilesContent()

    @Composable
    @Suppress("FunctionName")
    internal fun FilesContent() {
        ensurePrepared()
        val scheme = MaterialTheme.colorScheme
        if (editorOnly) {
            Box(Modifier.fillMaxSize().background(scheme.surface)) {
                EditorPane()
            }
            return
        }
        Box(Modifier.fillMaxSize().background(scheme.surface)) {
            Row(Modifier.fillMaxSize()) {
                Pane(Side.LEFT, Modifier.weight(1f).fillMaxHeight())
                if (dualPane) {
                    Box(Modifier.width(0.7.dp).fillMaxHeight().background(scheme.outlineVariant))
                    Pane(Side.RIGHT, Modifier.weight(1f).fillMaxHeight())
                }
            }
            // 关闭时立即移除编辑区，避免退场期间仍能触发保存等动作。
            if (editorVisible) EditorPane()
        }
    }

    /** 仅组合可见行。重新列举时骨架屏用临时滚动位置，选中文件或切回标签不会跳到页首。 */
    @Composable
    @Suppress("FunctionName")
    private fun Pane(
        side: Side,
        modifier: Modifier = Modifier,
    ) {
        val left = side == Side.LEFT
        val pack = if (left) archive else null
        val dir = if (left) current else rightDir ?: current
        val loading =
            when {
                pack != null -> archiveLoading
                left -> leftLoading && children == null
                else -> rightLoading && rightChildren == null
            }
        val scroll =
            when {
                loading -> rememberLazyListState()
                left -> leftScroll.state
                else -> rightScroll.state
            }
        val scheme = MaterialTheme.colorScheme
        val active = dualPane && activeSide == side
        val bg by animateColorAsState(
            if (active) scheme.primary.copy(alpha = 0.06f) else Color.Transparent,
            animationSpec = tween(Motion.SETTLE_MS.toInt(), easing = MotionM3),
            label = "files-active-pane",
        )
        val activate =
            if (dualPane && !active) {
                Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = if (left) "切换到左栏" else "切换到右栏",
                ) { switchSide(side) }
            } else {
                Modifier
            }
        Box(modifier.background(bg).then(activate)) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.fillMaxSize().filesScrollIndicator(scroll),
                contentPadding = PaddingValues(bottom = 28.dp),
            ) {
                if (pack != null) {
                    archiveContent(pack, loading)
                } else {
                    directoryContent(side, dir, loading)
                }
            }
        }
    }

    private fun LazyListScope.directoryContent(
        side: Side,
        dir: File,
        loading: Boolean,
    ) {
        val left = side == Side.LEFT
        val entries = if (left) children else rightChildren
        item(key = "location") {
            if (dualPane) WsSectionHeader(if (left) "左栏" else "右栏")
            WsInfoCard(
                iconRes = R.drawable.ic_folder,
                title = dir.name.ifEmpty { dir.absolutePath },
                lines = listOf(dir.absolutePath),
                onClick =
                    if (left) {
                        { DirectoryPicker.show(host, "跳转到目录", current) { open(it) } }
                    } else {
                        null
                    },
            )
            if (left) {
                FilesActionArea(
                    listOf(
                        WsAction(R.drawable.ic_file_add, "新建文件") { newFile() },
                        WsAction(R.drawable.ic_folder_add, "新建文件夹") { newFolder() },
                    ),
                )
            } else {
                FilesActionArea(
                    listOf(
                        WsAction(R.drawable.ic_file_add, "新建文件") {
                            rightDir = dir
                            switchSide(Side.RIGHT)
                            newFile()
                        },
                        WsAction(R.drawable.ic_file, "复制到右栏") { copyCurrentToRight() },
                    ),
                )
                FilesSelectionHint(selectedFile?.name)
            }
        }
        val (dirs, files) = entries.orEmpty().partition { it.isDir }
        item(key = "parent") {
            WsSectionHeader("目录")
            FilesCardRow(if (left) parentRow() else rightParentRow(), first = true, last = dirs.isEmpty())
        }
        if (loading || entries == null) {
            item(key = "status") {
                if (loading) {
                    FilesLoadingState("正在读取目录…")
                } else {
                    FilesStatusCard(
                        R.drawable.ic_info,
                        "无法读取此目录",
                        "目录可能已被移走或暂时不可用",
                        onRetry = { if (left) renderList() else renderRightPane() },
                    )
                }
            }
            return
        }
        itemsIndexed(dirs, key = { _, entry -> entry.file.absolutePath }) { index, entry ->
            FilesCardRow(if (left) entryRow(entry) else rightEntryRow(entry), first = false, last = index == dirs.lastIndex)
        }
        item(key = "files") { WsSectionHeader("文件") }
        val emptyMessage = filesEmptyMessage(files.size, loading)
        if (emptyMessage != null) {
            item(key = "empty") {
                FilesStatusCard(
                    R.drawable.ic_file,
                    emptyMessage,
                    if (left) "可在此目录中新建文件" else "可从左栏选择文件后复制到这里",
                )
            }
        }
        itemsIndexed(files, key = { _, entry -> entry.file.absolutePath }) { index, entry ->
            val selected = dualPane && selectedFile == entry.file
            FilesCardRow(
                row = if (left) entryRow(entry) else rightEntryRow(entry),
                first = index == 0,
                last = index == files.lastIndex,
                selected = selected,
                selectOnClick = left && dualPane && !entry.isArchive && !selected,
            )
        }
    }

    private fun LazyListScope.archiveContent(
        pack: File,
        loading: Boolean,
    ) {
        val entries = archiveEntries
        val kind = archiveKind.takeIf { it != ArchiveKit.Kind.UNKNOWN } ?: ArchiveKit.kindOf(pack)
        item(key = "archive") {
            val title = pack.name + if (archivePath.isEmpty()) "" else "/" + archivePath.trimEnd('/')
            val details = if (entries == null) "" else " · ${entries.size} 项 · ${readableSize(pack.length())}"
            WsInfoCard(
                iconRes = R.drawable.ic_archive,
                title = title,
                lines = listOf("${kind.label} 压缩包$details"),
            )
            if (entries != null) {
                FilesActionArea(listOf(WsAction(R.drawable.ic_folder, "解压到当前目录") { extractHere(pack) }))
            }
        }
        val (dirs, files) = entries.orEmpty().partition { it.isDir }
        // 失败、空包与尚在加载时也要保留上一级，包根可直接退出。
        item(key = "parent") {
            WsSectionHeader("目录")
            FilesCardRow(archiveParentRow(), first = true, last = dirs.isEmpty())
        }
        if (loading || entries.isNullOrEmpty()) {
            item(key = "status") {
                when {
                    loading -> {
                        FilesLoadingState("正在读取压缩包…")
                    }

                    entries == null -> {
                        FilesStatusCard(R.drawable.ic_info, "读取压缩包失败", "可能已损坏或格式不支持") {
                            renderArchiveList(pack)
                        }
                    }

                    else -> {
                        // 容器没就绪的 tar 返回空列表，不能误报为包内无条目。
                        val message =
                            ArchiveKit.unavailableReason(pack, host.env, kind)
                                ?: if (archivePath.isEmpty()) "这个压缩包里没有条目" else "此目录下没有内容"
                        FilesStatusCard(R.drawable.ic_folder, message, "返回上一级或退出压缩包继续浏览")
                    }
                }
            }
            return
        }
        // 压缩包允许重名条目，不能只用路径作为 LazyColumn 的键。
        itemsIndexed(dirs, key = { index, entry -> "dir:$index:${entry.path}" }) { index, entry ->
            FilesCardRow(archiveEntryRow(pack, entry), first = false, last = index == dirs.lastIndex)
        }
        item(key = "files") { WsSectionHeader("文件") }
        if (files.isEmpty()) {
            item(key = "empty") {
                FilesStatusCard(R.drawable.ic_file, "此目录下没有文件", "返回上一级查看压缩包中的其他目录")
            }
        }
        itemsIndexed(files, key = { index, entry -> "file:$index:${entry.path}" }) { index, entry ->
            FilesCardRow(archiveEntryRow(pack, entry), first = index == 0, last = index == files.lastIndex)
        }
    }

    /** 文件大小仅放在副标题里，避免手机双栏时尾标挤掉标题。 */
    private fun cardRow(
        iconRes: Int?,
        titleText: String,
        subtitleText: String? = null,
        minHeightDp: Int = 48,
        longClick: (() -> Unit)? = null,
        click: () -> Unit,
    ): WsRow =
        WsRow(
            iconRes = iconRes,
            title = titleText,
            subtitle = subtitleText,
            minHeightDp = minHeightDp,
            verticalPadDp = 12f,
            titleSp = 16f,
            subtitleSp = 14f,
            longClick = longClick,
            click = click,
        )

    /** 右栏的「上一级」：并入「目录」组首项，行为只改右栏位置。 */
    private fun rightParentRow(): WsRow {
        val dir = rightDir ?: current
        val parent = dir.parentFile
        return cardRow(
            R.drawable.ic_arrow_up,
            "..",
            parent?.absolutePath ?: "已是设备根目录",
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

    private fun rightEntryRow(info: EntryInfo): WsRow {
        val file = info.file
        return cardRow(
            when {
                info.isDir -> R.drawable.ic_folder
                info.isArchive -> R.drawable.ic_archive
                else -> fileIcon(file.name)
            },
            file.name,
            // 大小在后台列举时已算好，不在组合期逐行 stat（OCR medium）。
            if (info.isDir) "目录 · ${info.childCount} 项" else readableSize(info.length),
            minHeightDp = 48,
            click = {
                if (info.isDir) {
                    rightDir = file
                    renderRightPane()
                } else {
                    openFileSmart(file)
                }
            },
            longClick = { showActions(file, Side.RIGHT) },
        )
    }

    // ------------------------------------------------------------ 编辑器界面

    @Composable
    @Suppress("FunctionName")
    private fun EditorPane() {
        val scheme = MaterialTheme.colorScheme
        val text = editorText.text
        val rules = editorRules
        val palette = rememberCodePalette()
        // 与旧 View 同口径（HIGHLIGHT_DEBOUNCE_MS=120ms）：敲字时不逐键在主线程做整篇词法扫描，
        // 停 120ms 后再着色（OCR medium）。文件载入/刷新（editorResetTick 变）时立即着色。
        var highlightSource by remember(editorResetTick) { mutableStateOf(text) }
        LaunchedEffect(text, editorResetTick) {
            if (highlightSource != text) {
                delay(HIGHLIGHT_DEBOUNCE_MS)
                highlightSource = text
            }
        }
        val highlighted: AnnotatedString? =
            remember(highlightSource, rules, palette) {
                if (rules == null || highlightSource.length > CodeHighlighter.MAX_HIGHLIGHT_CHARS) {
                    null
                } else {
                    highlightText(highlightSource, rules, palette)
                }
            }
        Column(Modifier.fillMaxSize().background(scheme.surface)) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, top = 12.dp, end = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(scheme.surfaceContainerHigh)
                            .clickable { closeEditor() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_arrow_back),
                        contentDescription = "关闭编辑器",
                        tint = scheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = editorTitle,
                    color = scheme.onSurface,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EditorChip("预览") { toggleMarkdownPreview() }
                EditorChip("转到行") { gotoLine() }
                EditorChip("换行") { toggleWrap() }
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { saveEditor() }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(text = "保存", color = scheme.primary, fontSize = 14.sp)
                }
            }
            if (previewVisible) {
                MarkdownPreview(Modifier.weight(1f).fillMaxWidth())
            } else {
                EditorBody(highlighted, Modifier.weight(1f))
            }
            Text(
                text = editorStatus,
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 12.dp),
            )
        }
    }

    /** 编辑器头部的文字按钮。 */
    @Composable
    @Suppress("FunctionName")
    private fun EditorChip(
        text: String,
        click: () -> Unit,
    ) {
        Box(
            modifier =
                Modifier
                    .padding(end = 6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { click() }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Text(text = text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }

    /**
     * 编辑区：行号槽 + 文本。
     *
     * 行号槽是独立的一列，按文本布局的视觉行生成编号（自动换行的续行留空号），
     * 滚动时跟着正文整体上移；正文用 BasicTextField，颜色由词法扫描结果以
     * visualTransformation 的形式叠上去（文本本身不变，输入法组词不受影响）。
     */
    @Composable
    @Suppress("FunctionName")
    private fun EditorBody(
        highlighted: AnnotatedString?,
        modifier: Modifier = Modifier,
    ) {
        val scheme = MaterialTheme.colorScheme
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        val text = editorText.text
        val rules = editorRules
        val codeStyle =
            remember(codeSizeSp, scheme.onSurface) {
                TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = codeSizeSp.sp,
                    lineHeight = (codeSizeSp * 1.4f).sp,
                    color = scheme.onSurface,
                )
            }
        val layoutState = remember { mutableStateOf<TextLayoutResult?>(null) }
        val caretStart = editorText.selection.start
        val caretEnd = editorText.selection.end
        val caretLine =
            remember(text, caretStart, caretEnd, layoutState.value) {
                val lr = layoutState.value
                if (lr == null) 0 else lr.getLineForOffset(caretStart.coerceIn(0, text.length))
            }
        val gutter =
            remember(text, layoutState.value, caretLine, scheme.primary, scheme.onSurfaceVariant, codeSizeSp) {
                buildGutter(text, layoutState.value, caretLine, scheme.primary, scheme.onSurfaceVariant)
            }
        // 去抖窗口里正文已变、高亮还是上一版文本：长度/内容对不上时退回无高亮纯文本，
        // 不能把旧文本的 AnnotatedString 套到新正文上。
        val visual =
            remember(text, highlighted) {
                val safe = highlighted?.takeIf { it.text == text }
                VisualTransformation { offsetMapping ->
                    TransformedText(safe ?: AnnotatedString(text), OffsetMapping.Identity)
                }
            }
        val guideLevels =
            remember(text, rules, indentUnit) {
                if (rules == null) 0 else maxIndentLevels(text, indentUnit)
            }
        val guideStepPx =
            remember(codeSizeSp, indentUnit) {
                textMeasurer
                    .measure(indentUnit, codeStyle)
                    .size.width
                    .toFloat()
            }
        val guideColor = scheme.onSurfaceVariant.copy(alpha = 0.18f)
        val currentLineTint = scheme.primary.copy(alpha = 0.10f)
        val padLeftPx = with(density) { 6.dp.toPx() }
        val padTopPx = with(density) { 6.dp.toPx() }
        // 行号位数与槽宽按文本/字号缓存：EditorBody 会因光标移动重组，不能每次都全文数
        // 换行再量一次（OCR low）。
        val digits =
            remember(text) {
                text
                    .count { it == '\n' }
                    .plus(1)
                    .toString()
                    .length
            }
        val gutterWidth =
            remember(digits, codeStyle, density, textMeasurer) {
                with(density) {
                    textMeasurer
                        .measure("8".repeat(digits.coerceAtLeast(1)), codeStyle)
                        .size.width
                        .toDp() + 22.dp
                }
            }
        Row(modifier.fillMaxWidth()) {
            if (showLineNumbers) {
                Box(
                    modifier =
                        Modifier
                            .width(gutterWidth)
                            .fillMaxHeight()
                            .clipToBounds(),
                ) {
                    Text(
                        text = gutter,
                        style = codeStyle,
                        softWrap = false,
                        modifier =
                            Modifier
                                .offset { IntOffset(0, -editorVScroll.value) }
                                .padding(start = 12.dp, top = 6.dp, end = 10.dp, bottom = 14.dp),
                    )
                }
            }
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(editorVScroll),
            ) {
                val fieldModifier =
                    Modifier
                        .drawBehind {
                            // 当前行底色：铺满插入点所在那一整个显示行。
                            val lr = layoutState.value
                            if (lr != null) {
                                val line = lr.getLineForOffset(editorText.selection.start.coerceIn(0, text.length))
                                val top = padTopPx + lr.getLineTop(line)
                                val bottom = padTopPx + lr.getLineBottom(line)
                                drawRect(
                                    color = currentLineTint,
                                    topLeft = Offset(0f, top),
                                    size = Size(size.width, bottom - top),
                                )
                            }
                            // 缩进参考线：按制表宽度画竖线，只画到内容的最大缩进级别。
                            if (guideLevels > 0 && guideStepPx > 0f) {
                                for (level in 0 until guideLevels) {
                                    val x = padLeftPx + guideStepPx * (level + 1)
                                    if (x < size.width) {
                                        drawLine(
                                            color = guideColor,
                                            start = Offset(x, padTopPx),
                                            end = Offset(x, size.height),
                                            strokeWidth = 1f,
                                        )
                                    }
                                }
                            }
                        }.onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            handleEditorKey(event.nativeKeyEvent)
                        }
                if (wrapEnabled) {
                    BasicTextField(
                        value = editorText,
                        onValueChange = { onEditorValueChange(it) },
                        readOnly = !editorWritable,
                        modifier = fieldModifier.fillMaxWidth(),
                        textStyle = codeStyle,
                        cursorBrush = SolidColor(scheme.primary),
                        visualTransformation = visual,
                        onTextLayout = { layoutState.value = it },
                        decorationBox = { inner ->
                            Box(Modifier.padding(start = 6.dp, top = 6.dp, end = 14.dp, bottom = 14.dp)) {
                                inner()
                            }
                        },
                    )
                } else {
                    Box(Modifier.horizontalScroll(editorHScroll)) {
                        BasicTextField(
                            value = editorText,
                            onValueChange = { onEditorValueChange(it) },
                            readOnly = !editorWritable,
                            modifier = fieldModifier,
                            textStyle = codeStyle,
                            cursorBrush = SolidColor(scheme.primary),
                            visualTransformation = visual,
                            onTextLayout = { layoutState.value = it },
                            decorationBox = { inner ->
                                Box(Modifier.padding(start = 6.dp, top = 6.dp, end = 14.dp, bottom = 14.dp)) {
                                    inner()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    /**
     * Markdown 预览。
     *
     * 共享渲染器 [MarkdownRender] 只提供 View 侧的 Markwon 接口（表格/任务列表插件也都在
     * View 渲染路径里），这里用 AndroidView 承载一个 TextView 做渲染宿主，页面其余部分
     * 仍是 Compose。换掉它需要改 MarkdownRender（不在本次工作区迁移范围内）。
     */
    @Composable
    @Suppress("FunctionName")
    private fun MarkdownPreview(modifier: Modifier = Modifier) {
        val context = LocalContext.current
        val scheme = MaterialTheme.colorScheme
        val markwon = remember(context) { MarkdownRender.create(context) }
        val scroll = rememberScrollState()
        // 打字时预览与编辑区可能同屏：Markwon 解析整篇文档不能每个字符都跑一遍（OCR medium），
        // 用 150ms 防抖合并连续输入，只渲染最后一次文本。
        val renderedText = remember { mutableStateOf(editorText.text) }
        LaunchedEffect(Unit) {
            snapshotFlow { editorText.text }.collectLatest { latest ->
                delay(150)
                renderedText.value = latest
            }
        }
        // 上次真正交给 Markwon 的文本：无变化的重组（配色/尺寸变化）不重复解析。
        val lastRendered = remember { arrayOfNulls<String>(1) }
        Box(modifier.verticalScroll(scroll)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth(),
                factory = { ctx ->
                    TextView(ctx).apply {
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextIsSelectable(true)
                        setPadding(
                            (16 * ctx.resources.displayMetrics.density).toInt(),
                            (16 * ctx.resources.displayMetrics.density).toInt(),
                            (16 * ctx.resources.displayMetrics.density).toInt(),
                            (24 * ctx.resources.displayMetrics.density).toInt(),
                        )
                    }
                },
                update = { view ->
                    view.setTextColor(scheme.onSurface.toArgb())
                    val latest = renderedText.value
                    if (lastRendered[0] != latest) {
                        lastRendered[0] = latest
                        markwon.setMarkdown(view, latest)
                    }
                },
            )
        }
    }

    /** 词法高亮：文本本身不变，只按 token 叠颜色。 */
    private fun highlightText(
        text: String,
        rules: LanguageRules,
        palette: CodePalette,
    ): AnnotatedString =
        buildAnnotatedString {
            append(text)
            for (token in CodeLexer.scan(text, rules)) {
                val color =
                    when (token.kind) {
                        TokenKind.COMMENT -> palette.comment
                        TokenKind.STRING -> palette.string
                        TokenKind.NUMBER -> palette.number
                        TokenKind.KEYWORD -> palette.keyword
                        TokenKind.TYPE -> palette.type
                        TokenKind.FUNCTION -> palette.function
                        TokenKind.IDENT -> null
                    } ?: continue
                addStyle(
                    SpanStyle(
                        color = Color(color),
                        fontWeight =
                            if (token.kind == TokenKind.KEYWORD || token.kind == TokenKind.TYPE) {
                                FontWeight.Bold
                            } else {
                                null
                            },
                        fontStyle = if (token.kind == TokenKind.COMMENT) FontStyle.Italic else null,
                    ),
                    token.start.coerceIn(0, text.length),
                    token.end.coerceIn(0, text.length),
                )
            }
        }

    /** 行号槽：当前行用主题色加粗，其余弱化色；自动换行的续行留空号。 */
    private fun buildGutter(
        text: String,
        layout: TextLayoutResult?,
        caretLine: Int,
        active: Color,
        variant: Color,
    ): AnnotatedString =
        buildAnnotatedString {
            val visualCount = layout?.lineCount ?: 1
            var logical = 0
            for (i in 0 until visualCount) {
                val start =
                    if (layout != null) {
                        runCatching { layout.getLineStart(i) }.getOrDefault(0)
                    } else {
                        0
                    }
                val startsLogical = i == 0 || (start > 0 && start <= text.length && text[start - 1] == '\n')
                if (startsLogical) logical++
                val label = if (startsLogical) logical.toString() else " "
                withStyle(
                    SpanStyle(
                        color = if (i == caretLine) active else variant,
                        fontWeight = if (i == caretLine) FontWeight.Bold else null,
                    ),
                ) {
                    append(label)
                }
                if (i != visualCount - 1) append('\n')
            }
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

    // ------------------------------------------------------------ 编辑器逻辑

    /** 程序化设置正文（不当作一次用户编辑）。 */
    private fun setEditorText(
        content: String,
        caret: Int = 0,
    ) {
        editorText = TextFieldValue(content, TextRange(caret.coerceIn(0, content.length)))
        editorTotalLines = logicalLineCount(content)
    }

    /** 用户（输入法/按键）改动正文：走与旧 TextWatcher 同一套副作用。 */
    private fun onEditorValueChange(new: TextFieldValue) {
        val oldText = editorText.text
        val newText = new.text
        // 解绑到重组之间仍可能收到输入法回调；只读时保留选区变化，不收正文。
        if (!editorWritable && newText != oldText) return
        editorText = new
        if (newText != oldText) {
            editorEditRevision++
            editorTotalLines = logicalLineCount(newText)
            refreshDirty()
            refreshEditorChrome()
            // 程序化载入不走这里，只有用户真的敲了字才转预览为常驻。
            onEditorContentChanged()
        } else {
            // 只动了光标/选区：状态栏的行列号要跟着更新。
            refreshCursorStatus()
        }
    }

    /** 编辑器页用：按状态里记录的路径载入文件；文件没了就关掉这个标签。 */
    private fun loadFileFromState(prefetched: EditorContent?) {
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
        if (!file.isFile) return abortInitialLoad("文件已不存在")
        // 恢复持久化标签同样要守 2MB 上限，否则重启后可能把大文件整份读进内存。
        if (file.length() > MAX_EDIT_BYTES) return abortInitialLoad("文件超过 2 MB，未打开")
        // 文件页刚读过一遍正文：直接用它，别为了同一个文件再读一次。
        if (prefetched != null) {
            showEditor(file, prefetched, saved.optBoolean("markdown"))
            return
        }
        // 切到别的标签仍要完成首读；关闭、替换或重新绑定则作废，不能重新挂上保存队列。
        val token = ++reloadGeneration
        readInto(
            file,
            onFail = { if (token == reloadGeneration) abortInitialLoad(it) },
            done = {
                if (token != reloadGeneration) return@readInto
                // 外部删除没有 onFilesDeleted 通知，交付时再确认目标仍在。
                if (!file.isFile) return@readInto abortInitialLoad("文件已不存在")
                showEditor(file, it, saved.optBoolean("markdown"))
            },
        )
    }

    /** 首读失败还没有可保留的正文；移除空标签，让重试能重新读取同一路径。 */
    private fun abortInitialLoad(note: String) {
        reloadGeneration++
        toast(note)
        host.closePage(this)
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
        if (markdownEditing == on) return
        markdownEditing = on
        if (!on && previewVisible) previewVisible = false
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
        val current = editing
        if (current == null) {
            // 宿主已把 saved 改为新路径。首读在途时必须从新路径重读，未显示过的标签仍延迟加载。
            if (initialLoadStarted) loadFileFromState(prefetched = null)
            return
        }
        if (current.absolutePath != oldPath) return
        editing = newFile
        saves = saves?.let { EditorSaveQueue(newFile, it.version, ::startSave) }
        sizeCachePath = null
        refreshEditorTitle()
        refreshCursorStatus()
        toast("文件已移动到 ${newFile.name}")
    }

    /** 文件已被删除：保留正文，但解除保存目标，避免保存时把文件重新创建出来。 */
    fun detachDeletedFile(path: String) {
        val current = editing
        if (current == null) {
            if (initialLoadStarted && saved.optString("path") == path) abortInitialLoad("文件已被删除")
            return
        }
        if (current.absolutePath != path) return
        // detach 时就把文件名留下：普通编辑器标签的 state 只有 path/markdown，
        // 构造时的 saved 里没有 name；解除绑定后 path 也没了，不记这一笔
        // 标签栏就退回通用的「编辑器」，用户分不清保留的是哪个文件（OCR medium）。
        detachedName = current.name
        editing = null
        saves = null
        // 用独立的 detached 状态而不是 readOnlyPreview（#793）：
        // 后者会强清 dirty 并让 hasUnsavedEditor 失效，未保存编辑被静默丢弃。
        detachedFile = true
        // 解除绑定后状态栏改走只读分支：字节数按当前正文算，并清掉旧路径的大小缓存。
        previewBytes =
            editorText.text
                .toByteArray(editorCharset)
                .size
                .toLong()
        sizeCachePath = null
        refreshEditorTitle()
        refreshCursorStatus()
        toast("文件已被删除，当前内容不再写回磁盘")
    }

    /** 编辑器页用：顶部菜单里的关闭（会先问未保存的修改）。 */
    protected fun closeCurrentEditor() = closeEditor()

    private fun switchSide(side: Side) {
        // 单栏时右栏不可见，不能把操作目标切到一个看不见的栏上。
        if (!dualPane) return
        if (side == activeSide) return
        activeSide = side
    }

    private fun operationDir(): File = if (dualPane && activeSide == Side.RIGHT) rightDir ?: current else current

    // ------------------------------------------------------------ 编辑器逻辑（续）

    override fun onHidden() {
        openGeneration++
    }

    override fun onClosed() {
        // 切根和替换标签都直接调用 onClosed，不一定先经过 onHidden。
        main.removeCallbacks(dirtyTick)
        openGeneration++
        listGeneration++
        rightListGeneration++
        archiveGeneration++
        editing = null
        saves = null
    }

    /** 时间戳相同也可能是外部替换。读到同一版不动光标，读到新版先复核页面和编辑状态。 */
    private fun refreshEditorIfChangedOnDisk() {
        val queue = saves ?: return
        if (queue.busy) return
        val file = queue.file
        if (!file.isFile) {
            toast("文件已被外部删除，重新创建前会再确认")
            return
        }
        if (file.length() > MAX_EDIT_BYTES) {
            toast("磁盘上的文件已超过编辑上限，当前内容保留；保存前会再确认")
            return
        }
        val token = ++reloadGeneration
        readInto(
            file,
            onFail = { if (token == reloadGeneration && saves === queue) toast(it) },
            done = { content ->
                if (token != reloadGeneration || saves !== queue || queue.busy) return@readInto
                val (text, charset, lossy, version) = content
                if (version == queue.version) {
                    conflictVersion = null
                    return@readInto
                }
                // 等长替换的判脏是去抖的；异步读取期间也可能有新编辑。
                flushDirty()
                if (dirty) {
                    conflictVersion = version
                    toast("磁盘上的文件已被修改，当前未保存内容保留；保存前会再确认")
                    return@readInto
                }
                saves = EditorSaveQueue(file, version, ::startSave)
                originalText = text
                editorCharset = charset
                editorLossyDecode = lossy
                setEditorText(text, 0)
                markEditorLoaded()
                refreshEditorTitle()
                refreshCursorStatus()
                toast(if (lossy) "已重新载入磁盘内容（编码无法识别，保存已禁用）" else "已重新载入磁盘内容")
            },
        )
    }

    // -------------------------------------------------------------- 右栏

    private fun renderRightPane(retainEntries: Boolean = false) {
        if (!dualPane) return
        openGeneration++
        val dir = rightDir ?: current
        val locationChanged = rightScroll.navigateTo(dir)
        rightLoading = true
        if (locationChanged || !retainEntries) rightChildren = null
        // 目录列举放后台（OCR）：大目录 listFiles + 排序在主线程会明显卡顿。
        // `rightDir` 可能在列举途中被切换，用独立代际丢弃旧结果。
        val token = ++rightListGeneration
        host.background(
            work = {
                runCatching {
                    dir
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
            then = then@{ items ->
                if (token != rightListGeneration || (rightDir ?: current) != dir) return@then
                rightLoading = false
                rightChildren = items
            },
            onError = onError@{
                if (token != rightListGeneration) return@onError
                rightLoading = false
                // 与左栏同理：读取失败也要保留「上一级」，右栏才退得出去。
                rightChildren = null
            },
        )
    }

    private fun pickFile(file: File) {
        selectedFile = file
        toast("已选中 ${file.name}，可用右栏的「复制到右栏」")
        // 保留原有刷新与代际保护，重读期间不把刚选中的行替换成骨架屏。
        renderList(retainEntries = true)
        renderRightPane(retainEntries = true)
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

    private fun renderList(retainEntries: Boolean = false) {
        openGeneration++
        val pack = archive
        val locationChanged = leftScroll.navigateTo(pack ?: current, if (pack == null) null else archivePath)
        if (pack != null) {
            renderArchiveList(pack)
            return
        }
        // 目录列举放后台（#64）：大目录 listFiles + 排序在主线程会明显卡顿。
        // 捕获本次目录与代际，回来时目录已换就丢弃，避免旧结果覆盖新目录。
        // 逐条的子目录项数、大小、修改时间也在这里一次算好（OCR）：渲染行时
        // 再 stat / 读子目录，会让整屏条目变成成百上千次主线程 IO。
        val dirSnapshot = current
        val token = ++listGeneration
        leftLoading = true
        if (locationChanged || !retainEntries) children = null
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
            then = then@{ items ->
                if (token != listGeneration || current != dirSnapshot) return@then
                leftLoading = false
                children = items
            },
            onError = onError@{
                if (token != listGeneration) return@onError
                leftLoading = false
                // 读取抛异常时也走同一套渲染：至少保留「上一级」，用户退得出去。
                children = null
            },
        )
    }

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
        archiveLoading = true
        archiveEntries = null
        host.background(
            work = { ArchiveKit.list(pack, pathSnapshot, host.env, kind) },
            then = then@{ entries ->
                if (token != archiveGeneration || archivePath != pathSnapshot) return@then
                archiveLoading = false
                archiveEntries = entries
            },
            onError = onError@{
                if (token != archiveGeneration || archivePath != pathSnapshot) return@onError
                archiveLoading = false
                archiveEntries = null
            },
        )
    }

    /** 压缩包内的「上一级」：并入「目录」组首项，包根再往上就退出压缩包。 */
    private fun archiveParentRow(): WsRow {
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
    ): WsRow {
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
        val token = ++openGeneration
        if (entry.size > MAX_EDIT_BYTES) {
            toast("文件过大，未打开")
            return
        }
        toast("正在读取…")
        val kind = archiveKind
        host.background(
            work = { ArchiveKit.readText(pack, entry.path, host.env, kind = kind) },
            then = then@{ text ->
                if (token != openGeneration) return@then
                if (text == null) {
                    toast("无法读取，可能是二进制文件或超过上限")
                } else {
                    // 压缩包内预览同样走独立的编辑器页，只读、不绑定可写文件。
                    host.openReadOnlyEditor(entry.name, text)
                }
            },
            onError = { if (token == openGeneration) toast("读取失败") },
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
        saves = null
        readOnlyPreview = true
        markdownEditing = false
        editorCharset = Charsets.UTF_8
        editorLossyDecode = false
        originalText = content
        previewBytes = content.toByteArray(Charsets.UTF_8).size.toLong()
        dirty = false
        editorRules = CodeHighlighter.detect(name)
        indentUnit = if (editorRules == null) "    " else detectIndentUnit(content)
        refreshEditorTitle()
        setEditorText(content, 0)
        markEditorLoaded()
        editorVisible = true
        previewVisible = false
        refreshCursorStatus()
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
                    WorkspaceZip.extract(pack, target)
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
     * 列表首项的「上一级」：与目录条目同形，但用「..」表达层级而不是目录名。
     *
     * 不写「上一级」三个字：它在列表里要和真实目录区分开，`..` 是文件管理器的通用
     * 写法，副标题给出父目录路径，长按/读屏也能知道返回的是哪里。
     */
    private fun parentRow(): WsRow {
        val parent = current.parentFile
        return cardRow(
            R.drawable.ic_arrow_up,
            "..",
            parent?.absolutePath ?: "已是设备根目录",
            minHeightDp = 48,
            click = { parent?.let { open(it) } ?: toast("已是设备根目录") },
        )
    }

    private fun entryRow(info: EntryInfo): WsRow {
        val file = info.file
        val isDir = info.isDir
        val icon =
            when {
                isDir -> R.drawable.ic_folder
                info.isArchive -> R.drawable.ic_archive
                else -> fileIcon(file.name)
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
        sheet.content {
            if (!isDir && ArchiveKit.isArchive(file)) {
                // 压缩包：打开（浏览）与解压是两个最常用的动作，放最上面
                FilesSheetRow(R.drawable.ic_folder, "打开压缩包") {
                    sheet.dismiss()
                    enterArchive(file)
                }
                FilesSheetRow(R.drawable.ic_file_add, "解压到当前目录") {
                    sheet.dismiss()
                    extractHere(file)
                }
            }
            if (!isDir && !ArchiveKit.isArchive(file)) {
                FilesSheetRow(R.drawable.ic_file, "打开") {
                    sheet.dismiss()
                    openFile(file)
                }
            }
            if (!isDir) {
                FilesSheetRow(R.drawable.ic_file, "打开方式") {
                    sheet.dismiss()
                    showOpenWith(file)
                }
            }
            if (dualPane) {
                FilesSheetRow(R.drawable.ic_file_add, "复制到另一栏") {
                    sheet.dismiss()
                    copyFileToDir(file, otherPaneDir())
                }
                FilesSheetRow(R.drawable.ic_folder, "移动到另一栏") {
                    sheet.dismiss()
                    moveToDir(file, otherPaneDir())
                }
            }
            FilesSheetRow(R.drawable.ic_edit, "重命名") {
                sheet.dismiss()
                rename(file)
            }
            FilesSheetRow(R.drawable.ic_folder, "移动到") {
                sheet.dismiss()
                move(file)
            }
            FilesSheetRow(R.drawable.ic_trash, "删除", destructive = true) {
                sheet.dismiss()
                confirmDelete(file)
            }
        }
        sheet.show()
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
        sheet.content {
            Text(
                text = "删除后无法恢复。",
                color = MaterialTheme.colorScheme.error,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = file.absolutePath,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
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
        val input = mutableStateOf(initial)
        var error by mutableStateOf<String?>(null)
        sheet.content {
            OutlinedTextField(
                value = input.value,
                onValueChange = {
                    input.value = it
                    error = null
                },
                singleLine = true,
                label = { Text(caption) },
                isError = error != null,
                supportingText =
                    error?.let { message ->
                        { Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                    },
                shape = RoundedCornerShape(WsCardCorner),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        sheet.primaryAction("确定") {
            val name = input.value.trim()
            val bad = invalidNameReason(name)
            if (bad != null) {
                error = bad
                return@primaryAction
            }
            sheet.dismiss()
            onDone(name)
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    // -------------------------------------------------------------- 编辑增强

    private fun isMarkdownFile(file: File): Boolean = file.extension.lowercase() in setOf("md", "markdown", "mdown", "mkd")

    private fun toggleMarkdownPreview() {
        if (!markdownEditing) {
            toast("请先用 Markdown 编辑器打开")
            return
        }
        previewVisible = !previewVisible
    }

    /** 当前行底色/行号/光标位置变化后的刷新：状态栏立即更新，行号由布局回调驱动。 */
    private fun refreshEditorChrome() {
        refreshCursorStatus()
    }

    /** 文本的逻辑行数（按 `\n` 数），与自动换行无关。 */
    private fun logicalLineCount(text: CharSequence): Int {
        var lines = 1
        for (ch in text) if (ch == '\n') lines++
        return lines
    }

    // -------------------------------------------------------------- 编辑增强

    /** 标题上的脏标记：与 VS Code 的未保存圆点同一语义，未改动则撤下。 */
    private fun refreshDirty() {
        if (readOnlyPreview) {
            // 压缩包内预览不可写：内容变化不进脏状态，关闭时不提示。
            dirty = false
            return
        }
        // detached（文件被删）仍要跟踪脏标记（#793）：正文还在编辑框里。
        if (editing == null && !detachedFile) return
        val text = editorText.text
        // 长度一变就能断定有改动：不必每个字符都把整篇复制出来比较。
        if (text.length != originalText?.length) {
            if (!dirty) {
                dirty = true
                refreshEditorTitle()
            }
            return
        }
        // 长度相同（替换字符、撤销回原文）才需要逐字比较，合并到一次延迟检查。
        main.removeCallbacks(dirtyTick)
        main.postDelayed(dirtyTick, 200L)
    }

    /** 长度没变时的完整比较：替换单个字符、撤销回原文都靠它判定。 */
    private fun compareDirty() {
        if (readOnlyPreview) return
        if (editing == null && !detachedFile) return
        val changed = editorText.text != originalText
        if (changed == dirty) return
        dirty = changed
        refreshEditorTitle()
    }

    /** 标题由文件名、Markdown、只读与脏点共同决定，避免几处赋值互相覆盖。 */
    private fun refreshEditorTitle() {
        val name = editing?.name ?: saved.optString("name").ifEmpty { "预览" }
        val parts = mutableListOf(name)
        if (markdownEditing) parts += "Markdown"
        if (readOnlyPreview) parts += "只读"
        // 非 UTF-8 显式标出来：保存会按这个编码写回，用户需要能看见。
        if (editorCharset != Charsets.UTF_8) parts += editorCharset.name()
        // 有损解码：正文含替换字符、保存已被禁用，标题上持续标出来。
        if (editorLossyDecode) parts += "编码不可识别"
        val base = parts.joinToString(" · ")
        editorTitle = if (dirty) "$base •" else base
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
    private fun handleEditorKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (!editorWritable) return false
        val value = editorText
        val text = value.text
        val start = value.selection.start
        val end = value.selection.end
        if (start < 0 || start != end) return false

        if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
            val indent = smartIndentFor(text, start)
            if (indent != null) {
                applyEditorValue(
                    TextFieldValue(
                        text.substring(0, start) + "\n" + indent.first + text.substring(start),
                        TextRange(start + 1 + indent.second),
                    ),
                )
                return true
            }
            return false
        }

        val typed = event.unicodeChar.toChar()
        val close = closerFor(typed)
        if (close != null) {
            // 右边已经是同一个右括号：不补新的，光标直接跳过。
            if (start < text.length && text[start] == close) {
                applyEditorValue(value.copy(selection = TextRange(start + 1)))
                return true
            }
            applyEditorValue(
                TextFieldValue(
                    text.substring(0, start) + "$typed$close" + text.substring(start),
                    TextRange(start + 1),
                ),
            )
            return true
        }
        // 手动敲右括号且正好落在对应左括号之后：跳过，避免出现重复的括号对。
        // 条件必须带上 text[start] == typed，否则会把用户真正想输入的字符吞掉。
        if (start > 0 && start < text.length &&
            text[start] == typed && isMatchingPair(text[start - 1], typed)
        ) {
            applyEditorValue(value.copy(selection = TextRange(start + 1)))
            return true
        }
        return false
    }

    /** 回车要插入的缩进与光标偏移量；返回 null 表示交给输入法默认换行。 */
    private fun smartIndentFor(
        text: String,
        caret: Int,
    ): Pair<String, Int>? {
        if (caret < 0 || caret > text.length) return null
        val before = text.substring(0, caret)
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
        val insert = indent + extra
        return insert to insert.length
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

    /** 按键/输入法改动正文后的统一入口：写状态并跑与 TextWatcher 同一套副作用。 */
    private fun applyEditorValue(value: TextFieldValue) {
        onEditorValueChange(value)
    }

    // -------------------------------------------------------------- 高亮与状态

    /** 底部状态：路径 · 大小 · 行数 · 行列 · 语言。 */
    private fun refreshCursorStatus() {
        // 只读预览（压缩包内文件）没有 editing，但它同样需要行列号：
        // 用 editing 判空会让整个状态栏在预览时完全不刷新（#514）。
        val file = editing
        // detached（文件被删）同样要刷新：否则解除绑定后状态栏整个冻住，
        // 刚算出的 previewBytes 也永远显示不出来（#793）。
        if (file == null && !readOnlyPreview && !detachedFile) return
        val text = editorText.text
        val caret = editorText.selection.start.coerceAtLeast(0)
        val pos = CaretPosition.of(text, caret, editorTotalLines)
        val language = editorRules?.name
        editorStatus =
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
            val text = editorText.text
            val clamped = target.coerceIn(1, logicalLineCount(text))
            var line = 1
            var index = 0
            while (index < text.length && line < clamped) {
                if (text[index] == '\n') line++
                index++
            }
            editorText = editorText.copy(selection = TextRange(index.coerceIn(0, text.length)))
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
        if (notify) toast(if (wrap) "已启用自动换行" else "已关闭自动换行")
    }

    /** 把外观页的代码显示设置应用到当前编辑器；从设置页返回时也会走这里。 */
    private fun applyCodeDisplaySettings() {
        val store = SettingsStore.get(host)
        codeSizeSp =
            SettingsStore.CODE_FONT_SIZES[
                store.codeFontSizeIndex.coerceIn(SettingsStore.CODE_FONT_SIZES.indices),
            ]
        showLineNumbers = store.showLineNumbers
        setWrap(store.wrapLongLines, notify = false)
    }

    private fun openFile(
        file: File,
        forceMarkdown: Boolean = false,
    ) {
        openGeneration++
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
        sheet.content {
            options.forEach { (mode, title, description) ->
                FilesSheetRow(
                    if (mode == OPEN_ARCHIVE) R.drawable.ic_archive else R.drawable.ic_file,
                    if (mode == currentMode) "$title（当前默认）" else title,
                    subtitle = description,
                    current = mode == currentMode,
                ) {
                    sheet.dismiss()
                    applyOpenMode(file, mode)
                }
                if (mode != currentMode) {
                    FilesSheetRow(R.drawable.ic_check, "将${title}设为默认") {
                        sheet.dismiss()
                        if (ext.isEmpty()) {
                            toast("无后缀文件不能设置默认打开方式")
                        } else {
                            openModePrefs().edit().putString("ext.$ext", mode).apply()
                            toast(".$ext 文件默认使用$title")
                            applyOpenMode(file, mode)
                        }
                    }
                }
            }
            if (ext.isNotEmpty() && currentMode != OPEN_AUTO) {
                FilesSheetRow(R.drawable.ic_refresh, "恢复自动选择") {
                    sheet.dismiss()
                    openModePrefs().edit().remove("ext.$ext").apply()
                    toast("已恢复 .$ext 文件的自动打开方式")
                }
            }
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    private fun applyOpenMode(
        file: File,
        mode: String,
    ) {
        openGeneration++
        when (mode) {
            OPEN_MARKDOWN -> openFile(file, forceMarkdown = true)
            OPEN_EDITOR -> openFile(file)
            OPEN_ARCHIVE -> enterArchive(file)
            OPEN_SYSTEM -> if (!openWithSystem(file)) toast("没有应用能打开这个文件")
            else -> openFileSmart(file)
        }
    }

    private fun openFileSmart(file: File) {
        val token = ++openGeneration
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
                    if (token == openGeneration && !openWithSystem(file)) tryArchiveByContent(file) { showInfo(file, note) }
                },
                // 正文已经读出来了，交给编辑器标签直接用，避免同一文件读两遍。
                done = { content ->
                    if (token != openGeneration) return@readInto
                    host.openEditor(
                        file.absolutePath,
                        preview = true,
                        markdown = isMarkdownFile(file),
                        prefetched = content,
                    )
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
        val token = openGeneration
        host.background(
            // 先确认真的能列出条目：有些文件只是碰巧以 PK 开头，ZipFile 会抛异常。
            work = { runCatching { ArchiveKit.list(file, "", host.env, ArchiveKit.Kind.ZIP) }.getOrDefault(emptyList()) },
            then = then@{ entries ->
                if (token != openGeneration) return@then
                if (entries.isEmpty()) {
                    onMiss()
                } else {
                    toast("按压缩包打开")
                    enterArchive(file, ArchiveKit.Kind.ZIP)
                }
            },
            onError = { if (token == openGeneration) onMiss() },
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
        done: (EditorContent) -> Unit,
    ) {
        host.background(
            work = {
                val bytes = file.readBytes()
                val decoded = decodeText(bytes)
                EditorContent(decoded.text, decoded.charset, decoded.lossy, EditorSavePolicy.version(bytes))
            },
            then = done,
            onError = { onFail("无法读取，可能是二进制文件") },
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

    /** 只有真正载入/刷新正文才重置滚动和高亮；切回标签会重新组合，但应保留两个滚动位置。 */
    private fun markEditorLoaded() {
        editorResetTick++
        editorVScroll = ScrollState(0)
        editorHScroll = ScrollState(0)
    }

    private fun showEditor(
        file: File?,
        loaded: EditorContent,
        markdown: Boolean,
        draft: Bundle? = null,
    ) {
        val (content, charset, lossy, version) = loaded
        editing = file
        saves = file?.let { EditorSaveQueue(it, version, ::startSave) }
        markdownEditing = markdown
        readOnlyPreview = false
        detachedFile = file == null
        detachedName = if (detachedFile) saved.optString("name") else ""
        if (detachedFile) previewBytes = content.toByteArray(charset).size.toLong()
        editorCharset = charset
        editorLossyDecode = lossy
        originalText = if (draft == null) content else draft.getString("original")
        sizeCachePath = null
        dirty = content != originalText
        editorRules = file?.let { rulesFor(it) }
        indentUnit = if (editorRules == null) "    " else detectIndentUnit(content)
        setEditorText(content, 0)
        if (draft != null) {
            editorText = editorText.copy(selection = TextRange(draft.getInt("start"), draft.getInt("end")))
            editorEditRevision = draft.getLong("revision")
            conflictVersion = draft.getString("conflict")
        }
        markEditorLoaded()
        editorVisible = true
        previewVisible = false
        // 统一由标题函数拼装，避免覆盖 Markdown 标识或脏点。
        refreshEditorTitle()
        refreshCursorStatus()
        if (lossy) toast("文件编码无法识别，已按只读查看；保存会损坏原文，已禁用")
    }

    /** 按当前文件的扩展名取词法规则。 */
    private fun rulesFor(file: File): LanguageRules? = CodeHighlighter.detect(file.name)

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
                    hasTarget = saves != null,
                    detached = detachedFile,
                    dirty = dirty,
                    externalConflict = conflictVersion != null,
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

            // 确认也要排队：前一笔保存可能刚好已经处理了这次冲突。
            EditorSavePolicy.Verdict.CONFIRM_OVERWRITE, EditorSavePolicy.Verdict.SAVE -> {
                Unit
            }
        }
        val text = editorText.text
        val encoded = EditorSavePolicy.encode(text, editorCharset)
        if (encoded.bytes == null) {
            toast("${encoded.error}；请改用 UTF-8 保存或移除这些字符")
            onDone?.invoke(false)
            return
        }
        reloadGeneration++
        saves?.enqueue(EditorSaveQueue.Request(editorEditRevision, text, encoded.bytes, onDone))
    }

    private fun startSave(
        queue: EditorSaveQueue,
        request: EditorSaveQueue.Request,
    ) {
        val conflict = conflictVersion
        if (conflict == null) {
            writeEditor(queue, request, queue.version)
            return
        }
        confirmOverwriteExternal { yes ->
            if (saves !== queue) return@confirmOverwriteExternal
            if (yes && request.revision == editorEditRevision) {
                writeEditor(queue, request, conflict)
            } else {
                queue.complete(request, null, editorEditRevision)
            }
        }
    }

    /** 覆盖外部改动前的确认（#789）。 */
    private fun confirmOverwriteExternal(onChoice: (Boolean) -> Unit) {
        // ComposeCodaSheet.dismiss() 在退出动画结束时也会派发 onDismiss，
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

    /** 无论刷新是否发现过冲突，都在后台改名之前复核原始字节版本。 */
    private fun writeEditor(
        queue: EditorSaveQueue,
        request: EditorSaveQueue.Request,
        expected: String,
    ) {
        host.background(
            work = { EditorSavePolicy.writeChecked(queue.file, request.bytes, expected) { !queue.closed } },
            then = { result ->
                if (saves !== queue) return@background
                when (result) {
                    is EditorSavePolicy.WriteResult.Conflict -> {
                        // 对话框打开期间又变了也要重新确认，不签发无限次覆盖许可。
                        conflictVersion = result.version
                        startSave(queue, request)
                    }

                    is EditorSavePolicy.WriteResult.Saved -> {
                        originalText = request.text
                        conflictVersion = null
                        sizeCachePath = null
                        dirty = editorText.text != request.text
                        refreshEditorTitle()
                        refreshCursorStatus()
                        toast(if (dirty) "已保存先前内容，当前修改未保存" else "已保存")
                        queue.complete(request, result.version, editorEditRevision)
                    }

                    EditorSavePolicy.WriteResult.Failed -> {
                        toast("保存失败")
                        queue.complete(request, null, editorEditRevision)
                    }
                }
            },
            onError = {
                if (saves === queue) {
                    toast("保存失败")
                    queue.complete(request, null, editorEditRevision)
                }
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
        // 写盘中撤销到旧基线时 dirty 为假，但写完以后这次撤销仍需保存。
        return dirty || saves?.busy == true
    }

    /** 立刻结算去抖中的判脏，不等 200ms（#791）。 */
    private fun flushDirty() {
        if (readOnlyPreview) return
        if (editing == null && !detachedFile) return
        main.removeCallbacks(dirtyTick)
        val original = originalText
        val changed =
            original == null ||
                EditorSavePolicy.isDirty(
                    original = original,
                    current = editorText.text,
                    debouncePending = true,
                )
        if (changed != dirty) {
            dirty = changed
            refreshEditorTitle()
        }
    }

    /** 关闭前询问；回调 true 才继续关闭。 */
    fun requestLeaveEditor(onDone: (Boolean) -> Unit) {
        val file = editing
        val queue = saves
        if (!hasUnsavedEditor()) {
            onDone(true)
            return
        }
        var answered = false
        // 用户是否已经点过某个动作。dismiss 的 onDismiss 迟到，不能覆盖已做的选择。
        var acted = false

        fun finish(ok: Boolean) {
            if (answered) return
            answered = true
            onDone(ok && queue === saves)
        }
        // detached（文件被删）也要问（#793）：正文还在，直接关掉就没了。
        val sheet = sheet().title("未保存的修改").subtitle(file?.name ?: "已删除的文件")
        sheet.content {
            Text(
                text = if (file == null) "文件已被删除，正文无法写回；关闭会丢失这些内容。" else "关闭前可以先把修改写回文件。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        }
        sheet.primaryAction(if (file == null) "仍然关闭" else "保存并关闭") {
            // 先标记「已做出选择」再 dismiss：dismiss 会在动画结束时派发 onDismiss，
            // 那时保存确认框可能还开着，finish(false) 会把 answered 抢先锁死，
            // 导致保存成功后标签再也关不掉。
            acted = true
            sheet.dismiss()
            if (queue !== saves) {
                finish(false)
            } else if (file == null) {
                dirty = false
                finish(true)
            } else {
                saveEditor(::finish)
            }
        }
        sheet.secondaryAction("放弃修改") {
            acted = true
            sheet.dismiss()
            if (queue === saves) dirty = false
            finish(true)
        }
        // 点遮罩或返回键等于取消：不关闭标签。已经选过就不再反悔。
        sheet.onDismiss { if (!acted) finish(false) }
        sheet.show()
    }

    private fun closeEditor() {
        requestLeaveEditor { ok -> if (ok) leaveEditor() }
    }

    private fun leaveEditor() {
        editing = null
        saves = null
        readOnlyPreview = false
        detachedFile = false
        detachedName = ""
        editorLossyDecode = false
        originalText = ""
        editorRules = null
        dirty = false
        indentUnit = "    "
        setEditorText("", 0)
        editorVisible = false
        previewVisible = false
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
        sheet.content {
            val variant = MaterialTheme.colorScheme.onSurfaceVariant
            Text(text = note, color = variant, fontSize = 13.sp)
            Text(
                text = "大小 ${readableSize(file.length())}",
                color = variant,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = "修改时间 ${timeFormat.format(Date(file.lastModified()))}",
                color = variant,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp),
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

    internal companion object {
        const val MAX_EDIT_BYTES = 2L * 1024 * 1024
        const val OPEN_AUTO = "auto"
        const val OPEN_MARKDOWN = "markdown"
        const val OPEN_EDITOR = "editor"
        const val OPEN_SYSTEM = "system"
        const val OPEN_ARCHIVE = "archive"

        /** 编辑时重新做整篇词法着色的去抖（与旧 View 的 HIGHLIGHT_DEBOUNCE_MS 同值）。 */
        const val HIGHLIGHT_DEBOUNCE_MS = 120L
    }
}
