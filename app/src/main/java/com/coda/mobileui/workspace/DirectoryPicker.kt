package com.coda.mobileui.workspace

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.WorkspaceRoots
import com.coda.mobileui.ui.ComposeCodaSheet
import java.io.File

/**
 * 目录选择器（Compose 版，#1136）：在卡片里逐级浏览目录，选定后回调。
 *
 * 只列目录，不做任何写入，避免误选到不可写的位置。
 *
 * 卡片是 [ComposeCodaSheet]，目录与子目录列表都是 Compose 状态（[PickerState]），
 * 进入子目录只是改状态、由重组刷新行列表；子目录的读取仍放在后台线程。
 */
object DirectoryPicker {
    fun show(
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        val sheet = ComposeCodaSheet(activity)
        bind(sheet, activity, caption, startAt, onPicked)
        sheet.show()
    }

    /**
     * 在一张**已经打开**的 Compose 卡片里就地显示目录选择器。
     *
     * 工作区菜单点"切换工作区目录"走这条路：菜单卡片原地换成选择器，不再关一张开一张。
     * 卡片尚未显示时（[show] 场景、或调用方稍后才 `show()`）不能走 [ComposeCodaSheet.navigate]
     * ——它只用于同卡换页，未显示时直接返回，会弹出一张空白卡片；这时直接填第一页。
     */
    fun attachTo(
        into: ComposeCodaSheet,
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        if (into.isShowing) {
            val state = PickerState(currentDirOf(startAt))
            into.navigate {
                title(caption)
                content { PickerContent(state) }
                primaryAction("选择此目录") { confirmAction(state, into, activity, onPicked) }
            }
            into.onDismiss { state.dispose() }
            state.load()
        } else {
            bind(into, activity, caption, startAt, onPicked)
        }
    }

    private fun bind(
        sheet: ComposeCodaSheet,
        activity: Activity,
        caption: String,
        startAt: File,
        onPicked: (File) -> Unit,
    ) {
        val state = PickerState(currentDirOf(startAt))
        sheet.title(caption)
        sheet.content { PickerContent(state) }
        sheet.primaryAction("选择此目录") { confirmAction(state, sheet, activity, onPicked) }
        sheet.onDismiss { state.dispose() }
        state.load()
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
     * 确认动作（两条入口共用）：解析目标 → 可写校验 → 回调 → 清理并关闭。
     */
    private fun confirmAction(
        state: PickerState,
        sheet: ComposeCodaSheet,
        activity: Activity,
        onPicked: (File) -> Unit,
    ) {
        val target = state.current
        // 可写探测仍是磁盘 IO（isDirectory + canWrite），不能挂在点击处理的主线程上
        // （OCR #958）：放到后台，回来再走回调。
        Bg.run {
            val ok = writable(target)
            pickerMain.post {
                if (!ok) {
                    Toast.makeText(activity, "该目录不可写，无法作为工作区", Toast.LENGTH_SHORT).show()
                    return@post
                }
                // 回调里抛异常也要保证清理（OCR #959）：否则卡片留在原地。
                try {
                    onPicked(target)
                } finally {
                    state.dispose()
                    sheet.dismiss()
                }
            }
        }
    }
}

/** 目录列表在后台线程读取，结果回主线程刷新状态。 */
private val pickerMain = Handler(Looper.getMainLooper())

/**
 * 选择器的浏览状态：当前目录、子目录列表与读取轮次。
 *
 * 列表读取放在后台线程（目录条目多时单次可达上百毫秒，原来在点击处理里同步
 * listFiles，连点会明显卡顿甚至在慢速/受保护存储上 ANR，OCR #992）。
 */
private class PickerState(
    startDir: File,
) {
    /** 当前浏览到的目录。 */
    var current by mutableStateOf(startDir)
        private set

    /** 子目录列表；null 表示还在读取。 */
    var children by mutableStateOf<List<File>?>(null)
        private set

    /** 读取失败（无权限/存储不可用）；空目录与读取失败必须分开（#505）。 */
    var failed by mutableStateOf(false)
        private set

    /** 读取轮次：快速连点两级时，先发的请求可能后回来，旧结果据此丢弃。 */
    private var generation = 0

    /** 进入某个目录并重新读取子目录。 */
    fun enter(dir: File) {
        current = dir
        load()
    }

    /** 读取当前目录的子目录。 */
    fun load() {
        val dir = current
        val gen = ++generation
        children = null
        failed = false
        Bg.run {
            // listFiles() 对「空目录」与「无权限/IO 错误」都返回 null，不能一律当空（#505）。
            // 目录/隐藏名过滤折进同一次遍历，不再为非目录条目物化 File 对象。
            val listed =
                runCatching {
                    dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
                }.getOrNull()
            val sorted = listed?.sortedBy { it.name.lowercase() }
            pickerMain.post {
                // 用户快速连点两级时，先发的请求可能后回来：目录已经变了就丢弃，
                // 否则旧结果会盖掉新目录的行。
                if (gen != generation) return@post
                if (sorted == null) {
                    failed = true
                    children = emptyList()
                } else {
                    failed = false
                    children = sorted
                }
            }
        }
    }

    /** 卡片关闭：让在途的读取结果作废。 */
    fun dispose() {
        generation++
    }
}

/** 选择器内容：路径 + 「上一级」 + 子目录（或读取失败的重试入口）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun PickerContent(state: PickerState) {
    val current = state.current
    val children = state.children
    Text(
        text = current.absolutePath,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    )
    val parent = current.parentFile
    if (parent != null) {
        PickerEntry("上一级", true) { state.enter(parent) }
    }
    when {
        children == null -> {
            // 读取中：只显示路径与「上一级」。
        }

        state.failed -> {
            PickerEntry("无法读取此目录（权限不足或存储不可用）", false) {}
            PickerEntry("重试", true) { state.load() }
        }

        else -> {
            if (children.isEmpty()) {
                PickerEntry("此目录下没有子目录", false) {}
            }
            children.forEach { dir ->
                PickerEntry(dir.name, true) { state.enter(dir) }
            }
        }
    }
}

/** 一行目录条目：触摸目标至少 48dp（旧版写死 14px，在 3x 屏上只有 4.7dp，#504）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun PickerEntry(
    name: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = name,
        color = MaterialTheme.colorScheme.onSurface,
        fontSize = 15.sp,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(vertical = 14.dp)
                .alpha(if (enabled) 1f else 0.5f),
    )
}
